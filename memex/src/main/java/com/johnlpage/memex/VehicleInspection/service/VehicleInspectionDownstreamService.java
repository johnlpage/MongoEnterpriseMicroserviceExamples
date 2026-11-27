package com.johnlpage.memex.VehicleInspection.service;

import com.johnlpage.memex.VehicleInspection.model.VehicleInspection;
import com.johnlpage.memex.VehicleInspection.repository.VehicleInspectionRepository;
import com.johnlpage.memex.security.MemexCallerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.bson.json.JsonObject;
import org.springframework.stereotype.Service;

import java.util.stream.Stream;

// This is intended for downstream service that want to get reported on or perhaps
// augmented data

@Service
public class VehicleInspectionDownstreamService {
    private static final Logger LOG = LoggerFactory.getLogger(VehicleInspectionDownstreamService.class);
    private final VehicleInspectionRepository repository;

    public VehicleInspectionDownstreamService(VehicleInspectionRepository repository) {
        this.repository = repository;
    }

    public Stream<JsonObject> nativeJsonExtractStream(String formatRequired) {
        return nativeJsonExtractStream(formatRequired, null);
    }

    public Stream<JsonObject> nativeJsonExtractStream(String formatRequired, MemexCallerContext caller) {
        logActingUser(caller);
        return repository.nativeJsonExtract(formatRequired, VehicleInspection.class);
    }

    public Stream<VehicleInspection> jsonExtractStream() {
        return jsonExtractStream(null);
    }

    public Stream<VehicleInspection> jsonExtractStream(MemexCallerContext caller) {
        logActingUser(caller);
        return repository.findAllBy();
    }

    private void logActingUser(MemexCallerContext caller) {
        if (caller != null && caller.actingUser() != null && !caller.actingUser().isBlank()) {
            LOG.info("Downstream service acting as end user '{}' with role {}", caller.actingUser(), caller.role());
        }
    }
}
