package com.johnlpage.memex.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.johnlpage.memex.VehicleInspection.model.VehicleInspection;
import java.util.List;
import java.util.function.Function;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.mapping.MongoPersistentEntity;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;

class MongoFieldPathMapperTest {

    private MongoPersistentEntity<?> inspectionEntity;
    private Function<Class<?>, MongoPersistentEntity<?>> entityLookup;

    @BeforeEach
    void setUp() {
        MongoMappingContext mappingContext = new MongoMappingContext();
        mappingContext.setSimpleTypeHolder(
                MongoCustomConversions.create(
                                MongoCustomConversions.MongoConverterConfigurationAdapter::useNativeDriverJavaTimeCodecs)
                        .getSimpleTypeHolder());
        inspectionEntity = mappingContext.getPersistentEntity(VehicleInspection.class);
        entityLookup = mappingContext::getPersistentEntity;
    }

    @Test
    void mapsIdAndExplicitFieldNames() {
        assertEquals("_id", map("testid"));
        assertEquals("lock_version", map("lockVersion"));
    }

    @Test
    void mapsNestedEntityPaths() {
        assertEquals("vehicle.model", map("vehicle.model"));
    }

    @Test
    void mapsAtlasSearchPathValuesInsideCompoundQueries() {
        Document search = Document.parse("""
                {
                  "compound": {
                    "must": [
                      { "equals": { "path": "testid", "value": 10001 } },
                      { "text": { "path": "lockVersion", "query": "1" } }
                    ]
                  }
                }
                """);

        Document mapped = MongoFieldPathMapper.mapAtlasSearchSpec(
                search, inspectionEntity, entityLookup);

        List<Document> clauses = mapped.getEmbedded(List.of("compound", "must"), List.class);
        assertEquals(
                "_id",
                clauses.get(0).getEmbedded(List.of("equals", "path"), String.class));
        assertEquals(
                "lock_version",
                clauses.get(1).getEmbedded(List.of("text", "path"), String.class));
    }

    @Test
    void mapsProjectionFields() {
        Document projection = Document.parse("""
                {
                  "testid": 1,
                  "lockVersion": 1,
                  "score": { "$meta": "searchScore" }
                }
                """);

        Document mapped = MongoFieldPathMapper.mapProjection(
                projection, inspectionEntity, entityLookup);

        assertEquals(1, mapped.get("_id"));
        assertEquals(1, mapped.get("lock_version"));
        assertEquals(
                "searchScore", mapped.getEmbedded(List.of("score", "$meta"), String.class));
    }

    private String map(String path) {
        return MongoFieldPathMapper.mapFieldPath(path, inspectionEntity, entityLookup);
    }
}
