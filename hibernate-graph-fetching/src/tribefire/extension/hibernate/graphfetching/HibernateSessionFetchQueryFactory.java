package tribefire.extension.hibernate.graphfetching;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.hibernate.SessionFactory;
import org.hibernate.engine.jdbc.connections.spi.ConnectionProvider;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.metamodel.spi.MetamodelImplementor;
import org.hibernate.persister.entity.AbstractEntityPersister;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.type.Type;

import com.braintribe.gm.graphfetching.api.query.FetchQuery;
import com.braintribe.gm.graphfetching.api.query.FetchQueryFactory;
import com.braintribe.gm.graphfetching.api.query.FetchQueryOptions;
import com.braintribe.model.generic.reflection.EntityType;
import com.braintribe.model.generic.reflection.EntityTypes;
import com.braintribe.model.generic.reflection.Property;

import tribefire.extension.hibernate.graphfetching.sql.HibernateEntityHierarchyOracle;
import tribefire.extension.hibernate.graphfetching.sql.HibernateEntityOracle;
import tribefire.extension.hibernate.graphfetching.sql.HibernatePolymorphicEntityOracle;
import tribefire.extension.hibernate.graphfetching.sql.HibernatePropertyOracle;
import tribefire.extension.hibernate.graphfetching.sql.HibernateSqlFetchQuery;
import tribefire.extension.hibernate.graphfetching.sql.PropertyIdentTuple;

public class HibernateSessionFetchQueryFactory implements FetchQueryFactory {
	@Override
	public boolean supportsParallelQueries() {
		return true;
	}

	private SessionFactoryImplementor sfi;
	private ConnectionProvider cp;
	private MetamodelImplementor metamodel;
	private Map<EntityType<?>, HibernateEntityOracle> entityOracles = new ConcurrentHashMap<>();
	private Map<String, HibernateEntityHierarchyOracle> entityHierarchyOracles = new ConcurrentHashMap<>();
	private final Map<String, List<AbstractEntityPersister>> entityHierarchyPersisters = new ConcurrentHashMap<>();
	
	public HibernateSessionFetchQueryFactory(SessionFactory sessionFactory) {
		super();
		this.sfi = (SessionFactoryImplementor) sessionFactory;
		this.cp = sfi.getServiceRegistry().getService(ConnectionProvider.class);
		this.metamodel = sfi.getMetamodel();
		
		for (EntityPersister p: metamodel.entityPersisters().values()) {
			if (!(p instanceof AbstractEntityPersister)) 
				continue;
			
			AbstractEntityPersister persister = (AbstractEntityPersister)p;
			
			if (!persister.isPolymorphic())
				continue;
				
			List<AbstractEntityPersister> persisters = entityHierarchyPersisters.computeIfAbsent(persister.getRootEntityName(), n -> new ArrayList<>());
			persisters.add(persister);
		}
	}
	
	public Connection getConnection() throws SQLException {
		return cp.getConnection();
	}
	
	public MetamodelImplementor getMetamodel() {
		return metamodel;
	}
	
	public SessionFactoryImplementor getSessionFactoryImplementor() {
		return sfi;
	}
	
	public HibernateEntityHierarchyOracle getHierarchyOracle(String rootName) {
		return entityHierarchyOracles.computeIfAbsent(rootName, this::buildHierarchyOracle);
	}
	
	private HibernateEntityHierarchyOracle buildHierarchyOracle(String rootName) {
		Map<PropertyIdentTuple, Property> scalarPropertyMap = new HashMap<>(); 
		Map<PropertyIdentTuple, Property> entityPropertyMap = new HashMap<>(); 
		
		String discriminatorColumn = null;
		String tableName;
		
		List<AbstractEntityPersister> persisters = entityHierarchyPersisters.get(rootName);
		Map<String, HibernatePolymorphicEntityOracle> polymorphicOracles = new HashMap<>();
		
		for (AbstractEntityPersister persister: persisters) {
			tableName = persister.getTableName();
			discriminatorColumn = persister.getDiscriminatorColumnName();
			EntityType<?> entityType = EntityTypes.get(persister.getEntityName());
			
			HibernatePolymorphicEntityOracle polymorphicEntityOracle = new HibernatePolymorphicEntityOracle(entityType);
			polymorphicOracles.put((String)persister.getDiscriminatorValue(), polymorphicEntityOracle);

			String[] propertyNames = persister.getPropertyNames();
			for (int i = 0; i < propertyNames.length; i++) {
				if (persister.isDefinedOnSubclass(i))
					continue;
				
				Type type = persister.getPropertyTypes()[i];
				if (type.isCollectionType())
					continue;

				String columnName = persister.getPropertyColumnNames(i)[0];
				String propertyName = propertyNames[i];
				Property property = entityType.getProperty(propertyName);
				PropertyIdentTuple key = new PropertyIdentTuple(property, tableName, columnName, type);

				Map<PropertyIdentTuple, Property> propertyMap = type.isEntityType()? entityPropertyMap: scalarPropertyMap;
				
				propertyMap.compute(key, (k,v) -> {
					if (v == null || v == property)
						return property;
					
					property.getDeclaringType().isAssignableFrom(v.getDeclaringType());
					return property;
				});
			}
		}
		
		List<HibernatePropertyOracle> scalarPropertyOracles = buildPropertyOracles(polymorphicOracles, scalarPropertyMap, false);
		List<HibernatePropertyOracle> entityPropertyOracles = buildPropertyOracles(polymorphicOracles, entityPropertyMap, true);
		
		return new HibernateEntityHierarchyOracle(discriminatorColumn, scalarPropertyOracles, entityPropertyOracles, polymorphicOracles);
	}
	
	private List<HibernatePropertyOracle> buildPropertyOracles(Map<String, HibernatePolymorphicEntityOracle> polymorphicOracles, Map<PropertyIdentTuple, Property> propertyMap, boolean entity) {
		List<HibernatePropertyOracle> propertyOracles = new ArrayList<>(propertyMap.size());
		
		for (Map.Entry<PropertyIdentTuple, Property> entry: propertyMap.entrySet()) {
			PropertyIdentTuple identTuple = entry.getKey();
			Property property = entry.getValue();
			HibernatePropertyOracle oracle = new HibernatePropertyOracle(identTuple.type(), property, identTuple.columnName(), this);
			propertyOracles.add(oracle);
		}
		
		propertyOracles.sort((o1, o2) -> o1.property().getName().compareTo(o2.property().getName()));
		
		for (HibernatePolymorphicEntityOracle polymorphicOracle: polymorphicOracles.values()) {
			EntityType<?> entityType = polymorphicOracle.entityType();
			int i = 0;
			List<Integer> positions = new ArrayList<>(propertyOracles.size());
			for (HibernatePropertyOracle propertyOracle: propertyOracles) {
				if (propertyOracle.property().getDeclaringType().isAssignableFrom(entityType))
					positions.add(i);
				i++;
			}
			
			int[] positionArray = positions.stream().mapToInt(Integer::intValue).toArray();
			
			if (entity)
				polymorphicOracle.setEntityPositions(positionArray);
			else
				polymorphicOracle.setScalarPositions(positionArray);
		}
		
		return propertyOracles;
	}
	
	public HibernateEntityOracle getOracle(EntityType<?> entityType) {
		return entityOracles.computeIfAbsent(entityType, this::buildOrache);
	}
	
	private HibernateEntityOracle buildOrache(EntityType<?> entityType) {
		AbstractEntityPersister entityPersister = (AbstractEntityPersister)metamodel.entityPersisters().get(entityType.getTypeSignature());
		return new HibernateEntityOracle(this, entityPersister, entityType);
	}

	@Override
	public FetchQuery createQuery(EntityType<?> entityType, String defaultPartition, FetchQueryOptions options) {
		return new HibernateSqlFetchQuery(this, entityType, defaultPartition, options);
	}
	
	@Override
	public boolean supportsSubTypeJoin() {
		return true;
	}
	

}
