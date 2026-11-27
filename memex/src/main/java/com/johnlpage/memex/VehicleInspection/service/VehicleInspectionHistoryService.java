package com.johnlpage.memex.VehicleInspection.service;

import com.johnlpage.memex.VehicleInspection.model.VehicleInspection;
import com.johnlpage.memex.VehicleInspection.repository.VehicleInspectionRepository;
import com.johnlpage.memex.security.MemexCallerContext;

import java.time.Instant;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// This is intended for downstream service that want to get reported on or perhaps
// augmented data

@Service
public class VehicleInspectionHistoryService {
    private static final Logger LOG = LoggerFactory.getLogger(VehicleInspectionHistoryService.class);
    private final VehicleInspectionRepository repository;

    public VehicleInspectionHistoryService(VehicleInspectionRepository repository) {
        this.repository = repository;
    }

    public Stream<VehicleInspection> asOfDate(Long id, Instant asOfDate) {
        return asOfDate(id, asOfDate, null);
    }

    public Stream<VehicleInspection> asOfDate(Long id, Instant asOfDate, MemexCallerContext caller) {
        if (caller != null && caller.actingUser() != null && !caller.actingUser().isBlank()) {
            LOG.info("History service acting as end user '{}' with role {}", caller.actingUser(), caller.role());
        }
        return repository.GetRecordByIdAsOfDate(id, asOfDate, VehicleInspection.class);
    }
}
