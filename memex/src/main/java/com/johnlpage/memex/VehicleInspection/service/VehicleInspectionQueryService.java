package com.johnlpage.memex.VehicleInspection.service;

import com.johnlpage.memex.VehicleInspection.model.VehicleInspection;
import com.johnlpage.memex.VehicleInspection.repository.VehicleInspectionRepository;
import com.johnlpage.memex.security.MemexCallerContext;

import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Example;
import org.springframework.data.domain.ExampleMatcher;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.stereotype.Service;

// This is just Layering Glue, Business logic goes here not direct database access
// That goes via the Repository, you may choose to add logging here for example

@Service
public class VehicleInspectionQueryService {
    public static final Class<VehicleInspection> MODELCLASS = VehicleInspection.class;
    private static final Logger LOG = LoggerFactory.getLogger(VehicleInspectionQueryService.class);
    private final VehicleInspectionRepository repository;

    public VehicleInspectionQueryService(VehicleInspectionRepository repository) {
        this.repository = repository;
    }

    public List<VehicleInspection> mongoDbNativeQuery(String jsonString) {
        return mongoDbNativeQuery(jsonString, null);
    }

    public List<VehicleInspection> mongoDbNativeQuery(String jsonString, MemexCallerContext caller) {
        logActingUser(caller);

        int cost = repository.costMongoDbNativeQuery(jsonString, MODELCLASS);
        LOG.info("Query cost is {}, running anyway. ", cost);

        // You could take various approaches here, allow some, deny some, send "bad" queries to
        // secondaries Perhaps even enforce additional limits of query clauses - COLLSCANs sorted
        // reverse by a date field and limited for example

        return repository.mongoDbNativeQuery(jsonString, MODELCLASS);
    }

    public List<VehicleInspection> atlasSearchQuery(String jsonString) {
        return atlasSearchQuery(jsonString, null);
    }

    public List<VehicleInspection> atlasSearchQuery(String jsonString, MemexCallerContext caller) {
        logActingUser(caller);
        return repository.atlasSearchQuery(jsonString, MODELCLASS);
    }

    public Optional<VehicleInspection> getById(Long id) {
        return getById(id, null);
    }

    public Optional<VehicleInspection> getById(Long id, MemexCallerContext caller) {
        logActingUser(caller);
        return repository.findById(id);
    }

    public Slice<VehicleInspection> getByExample(VehicleInspection probe, int page, int size) {
        return getByExample(probe, page, size, null);
    }

    public Slice<VehicleInspection> getByExample(VehicleInspection probe, int page, int size, MemexCallerContext caller) {
        logActingUser(caller);
        //This line means null values in example do not need ot be null in database
        ExampleMatcher matcher = ExampleMatcher.matching().withIgnoreNullValues();
        Example<VehicleInspection> example = Example.of(probe, matcher);
        return repository.findAll(example, PageRequest.of(page, size));
    }

    public Slice<VehicleInspection> getByVehicleModel(String model, int page, int size) {
        return getByVehicleModel(model, page, size, null);
    }

    public Slice<VehicleInspection> getByVehicleModel(String model, int page, int size, MemexCallerContext caller) {
        logActingUser(caller);
        return repository.findByVehicleModel(model,PageRequest.of(page,size));
    }

    private void logActingUser(MemexCallerContext caller) {
        if (caller != null && caller.actingUser() != null && !caller.actingUser().isBlank()) {
            LOG.info("Service acting as end user '{}' with role {}", caller.actingUser(), caller.role());
        }
    }

    public void recordCaller(MemexCallerContext caller) {
        logActingUser(caller);
    }

}
