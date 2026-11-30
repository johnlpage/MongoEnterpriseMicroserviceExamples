package com.johnlpage.memex.VehicleInspection.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.johnlpage.memex.VehicleInspection.service.*;
import com.johnlpage.memex.generics.dto.PageDto;
import com.johnlpage.memex.VehicleInspection.model.Vehicle;
import com.johnlpage.memex.VehicleInspection.model.VehicleInspection;
import com.johnlpage.memex.VehicleInspection.repository.VehicleInspectionRepository;
import com.johnlpage.memex.VehicleInspection.repository.VehicleRepository;
import com.johnlpage.memex.generics.service.MongoDbJsonStreamingLoaderService;
import com.johnlpage.memex.generics.service.DataLoadException;
import com.johnlpage.memex.util.UpdateStrategy;
import com.johnlpage.memex.mcp.McpEndpoint;
import com.johnlpage.memex.mcp.McpExposure;
import com.johnlpage.memex.security.MemexAccess;
import com.johnlpage.memex.security.MemexCallerContext;
import com.johnlpage.memex.security.MemexOperation;
import com.johnlpage.memex.security.MemexSecurity;
import jakarta.servlet.http.HttpServletRequest;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Iterator;
import java.util.List;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import lombok.RequiredArgsConstructor;
import org.bson.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Slice;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api")
public class VehicleInspectionController {

    private static final Logger LOG = LoggerFactory.getLogger(VehicleInspectionController.class);
    private final VehicleInspectionQueryService queryService;
    private final VehicleInspectionJsonLoaderService loaderService;
    private final VehicleInspectionPreWriteTriggerService preWriteTriggerService;
    private final VehicleInspectionHistoryTriggerService postWriteTriggerService;
    private final VehicleInspectionDownstreamService downstreamService;
    private final VehicleInspectionHistoryService historyService;
    private final VehicleInspectionInvalidDataHandlerService invalidDataHandlerService;

    private final ObjectMapper objectMapper;
    private final VehicleInspectionRepository vehicleInspectionRepository;
    private final MemexSecurity memexSecurity;

    /**
     * Added To Demonstrate, Skipping service layer for simplicity
     */
    private final VehicleRepository vehicleRepository;

    @GetMapping("/vehicles/id/{id}")
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Get a vehicle and its associated inspections by vehicle ID.")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<Vehicle> vehicleById(@PathVariable("id") Long id, HttpServletRequest request) {
        queryService.recordCaller(memexSecurity.contextFor(request));
        // Vehicles are embedde din inspections but can still have their own repository
        return vehicleRepository
                .findByVehicleIdWithInspections(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }


    /**
     * This could be something that reads a file, or even from a Kafka Queue as long as it gets a
     * stream of JSON data - using an HTTP endpoint to demonstrate.
     */
    @PostMapping("/inspections")
    @McpEndpoint(exposure = McpExposure.NOT_EXPOSED, description = "Bulk-load inspection records from a JSON stream; modifies stored data.")
    @MemexAccess(MemexOperation.WRITE)
    public ResponseEntity<MongoDbJsonStreamingLoaderService.JsonStreamingLoadResponse> loadFromStream(
            HttpServletRequest request,
            @RequestParam(name = "futz", required = false, defaultValue = "false") Boolean futz,
            @RequestParam(name = "updateStrategy", required = false, defaultValue = "REPLACE")
            UpdateStrategy updateStrategy) {
        LOG.info("Load data from JSON stream starting...");
        queryService.recordCaller(memexSecurity.contextFor(request));
        MongoDbJsonStreamingLoaderService.JsonStreamingLoadResponse returnValue;
        try {
            returnValue =
                    loaderService.loadFromJsonStream(
                            request.getInputStream(),
                            VehicleInspection.class,
                            invalidDataHandlerService,
                            updateStrategy,
                            futz ? preWriteTriggerService : null,
                            updateStrategy.equals(UpdateStrategy.UPDATEWITHHISTORY)
                                    ? postWriteTriggerService
                                    : null);

            return new ResponseEntity<>(returnValue, HttpStatus.OK);
        } catch (DataLoadException e) {
            returnValue =
                    new MongoDbJsonStreamingLoaderService.JsonStreamingLoadResponse(
                            e.getUpdates(), e.getDeletes(), e.getInserts(), false, e.getMessage());

            // Log the exception if necessary and return HTTP 500 Internal Server Error
            return new ResponseEntity<>(returnValue, HttpStatus.MULTI_STATUS);
        } catch (Exception e) {
            LOG.error(e.getMessage());
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
    }

    /**
     * Get By ID -
     */
    @GetMapping("/inspections/id/{id}")
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Get one inspection record by its ID.")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<VehicleInspection> getById(@PathVariable("id") Long id, HttpServletRequest request) {
        // While you can to straight to the repository it's best practise to use a service.
        return queryService
                .getById(id, memexSecurity.contextFor(request))
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }


    /**
     * JPA Get By Example Query - Needs an Index to be efficient It still finds ALL the results each
     * time and returns a subset
     */
    @GetMapping("/inspections/model/{model}")
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Find inspections by vehicle model using zero-based page and size parameters.")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<PageDto<VehicleInspection>> getInspectionsByModel(
            @PathVariable("model") String model,
            @RequestParam(name = "page", required = false, defaultValue = "0") int page,
            @RequestParam(name = "size", required = false, defaultValue = "10") int size,
            HttpServletRequest request) {

        // Use the line below for immutable model
        // VehicleInspection probe = VehicleInspection.builder().model(model).build();
        Slice<VehicleInspection> returnPage = queryService.getByVehicleModel(model, page, size, memexSecurity.contextFor(request));
        PageDto<VehicleInspection> entity = new PageDto<>(returnPage);
        return ResponseEntity.ok(entity);
    }

    /**
     * JPA Get By Example Query , pass in some fields get matching in pages
     * Post as we are sending a body
     */

    @PostMapping("/inspections/byExample")
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Find inspection records matching the non-null fields in the supplied example; supports paging.")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<PageDto<VehicleInspection>> getInspectionByExample(
            @RequestBody VehicleInspection example,
            @RequestParam(name = "page", required = false, defaultValue = "0") int page,
            @RequestParam(name = "size", required = false, defaultValue = "10") int size,
            HttpServletRequest request) {
        Slice<VehicleInspection> returnPage = queryService.getByExample(example, page, size, memexSecurity.contextFor(request));
        PageDto<VehicleInspection> entity = new PageDto<>(returnPage);
        return ResponseEntity.ok(entity);
    }

    /**
     * This is a very "Raw" API interface that lets the caller design their own query and projection
     * etc.
     */
    @PostMapping(value = "/inspections/query", produces = MediaType.APPLICATION_JSON_VALUE)
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Run a read-only MongoDB filter, projection, sort, skip, and limit query against inspections. The default result limit is 1000.", requestSchema = """
        {"type":"object","properties":{"filter":{"type":"object","additionalProperties":true},"projection":{"type":"object","additionalProperties":{"type":"integer","enum":[0,1]}},"sort":{"type":"object","additionalProperties":{"type":"integer","enum":[-1,1]}},"skip":{"type":"integer","minimum":0,"default":0},"limit":{"type":"integer","minimum":1,"maximum":1000,"default":1000}},"additionalProperties":false}
        """, responseSchema = "{\"type\":\"array\",\"items\":{\"$ref\":\"#/components/schemas/VehicleInspection\"}}")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<String> mongoQuery(@RequestBody String requestBody, HttpServletRequest request) {

        try {
            List<VehicleInspection> result = queryService.mongoDbNativeQuery(requestBody, memexSecurity.contextFor(request));
            // Convert list to JSON string
            String jsonResult = objectMapper.writeValueAsString(result);
            return ResponseEntity.ok(jsonResult);
        } catch (Exception e) {
            return ResponseEntity.status(500).body("Error " + e.getMessage());
        }
    }

    @PostMapping("/inspections/search")
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Search inspection records using an Atlas Search request with optional projection. The default result limit is 1000.", requestSchema = """
        {"type":"object","properties":{"search":{"type":"object","description":"Atlas Search operator specification"},"projection":{"type":"object","additionalProperties":{"type":"integer","enum":[0,1]}},"skip":{"type":"integer","minimum":0,"default":0},"limit":{"type":"integer","minimum":1,"maximum":1000,"default":1000}},"required":["search"],"additionalProperties":false}
        """, responseSchema = "{\"type\":\"array\",\"items\":{\"$ref\":\"#/components/schemas/VehicleInspection\"}}")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<String> atlasSearchQuery(@RequestBody String requestBody, HttpServletRequest request) {

        try {
            List<VehicleInspection> result = queryService.atlasSearchQuery(requestBody, memexSecurity.contextFor(request));
            // Convert list to JSON string
            String jsonResult = objectMapper.writeValueAsString(result);
            return ResponseEntity.ok(jsonResult);
        } catch (Exception e) {
            return ResponseEntity.status(500).body("Error "+e.getMessage()) ;
        }
    }

    /**
     * If we want to stream back data we can do it like this (or Flux and Reactive Mongo) This does
     * all the mapping in the client from Document->VI->JSON - we can do this faster By skipping the
     * object creation and doing it all in a projection on the server. Then using RAWBsonDocument
     */
    @GetMapping(value = "/inspections/json", produces = MediaType.APPLICATION_JSON_VALUE)
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Stream inspection records as newline-delimited JSON; MCP returns at most 256 KiB.")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<StreamingResponseBody> streamJson(HttpServletRequest request) {
        MemexCallerContext caller = memexSecurity.contextFor(request);

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                        outputStream ->
                                writeDocumentsToOutputStream(outputStream, downstreamService.jsonExtractStream(caller)));
    }

    /**
     * Native version of streamJson using RAWBson to populate JSONObject, this uses abotu half the CPU
     * Have to tell MongoDB how to do any mapping of fields in the format though.
     */
    @GetMapping(value = {"/inspections/json/native", "/inspections/jsonnative"}, produces = MediaType.APPLICATION_JSON_VALUE)
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Stream inspection records using the native BSON projection as newline-delimited JSON; MCP returns at most 256 KiB.")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<StreamingResponseBody> streamJsonNative(HttpServletRequest request) {
        MemexCallerContext caller = memexSecurity.contextFor(request);

        String formatRequired =
                """
                        {
                          "testid": "$_id",
                          "testdate": 1,
                          "testclass":1,
                          "testtype": 1,
                          "testresult": 1,
                          "testmileage": 1,
                          "postcode": 1,
                          "fuel": 1,
                          "capacity": 1,
                          "firstusedate": 1,
                          "faileditems":1,
                          "vehicle": 1
                        }
                        """;

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                        outputStream -> {
                            try (BufferedOutputStream bufferedOutputStream =
                                         new BufferedOutputStream(outputStream);
                                 Stream<JsonObject> stream =
                                          downstreamService.nativeJsonExtractStream(formatRequired, caller)) {
                                for (JsonObject jsonObject : (Iterable<JsonObject>) stream::iterator) {
                                    bufferedOutputStream.write(jsonObject.getJson().getBytes(StandardCharsets.UTF_8));
                                    bufferedOutputStream.write('\n');
                                }
                            } catch (IOException e) {
                                LOG.error(
                                        "Error during streaming jsonObjects using native mode: {}", e.getMessage());
                            }
                        });
    }

    /**
     * Get historical data as of a specific date.
     * Returns 404 with a JSON body if the record had no history at or before the given time.
     */
    @GetMapping(value = "/inspections/asOf", produces = MediaType.APPLICATION_JSON_VALUE)
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Reconstruct an inspection by ID as of a UTC timestamp formatted yyyyMMddHHmmss; requires UPDATEWITHHISTORY-loaded data.")
    @MemexAccess(MemexOperation.READ)
    public ResponseEntity<StreamingResponseBody> dataAtDate(
            @RequestParam(name = "asOfDate") @DateTimeFormat(pattern = "yyyyMMddHHmmss") LocalDateTime asOfDateParam,
            @RequestParam(name = "id") Long id,
            HttpServletRequest request) {
        MemexCallerContext caller = memexSecurity.contextFor(request);
        Instant asOfDate = asOfDateParam.atZone(ZoneOffset.UTC).toInstant();

        // Fetch the first record before committing the response, so "no history" can be a 404.
        Stream<VehicleInspection> records = historyService.asOfDate(id, asOfDate, caller);
        Iterator<VehicleInspection> iterator = records.iterator();
        if (!iterator.hasNext()) {
            records.close();
            byte[] notFound = "{\"error\":\"not_found\",\"message\":\"No matching record found\"}".getBytes(StandardCharsets.UTF_8);
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON)
                .body(outputStream -> outputStream.write(notFound));
        }
        VehicleInspection first = iterator.next();
        Stream<VehicleInspection> rest =
                StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, Spliterator.ORDERED), false);
        Stream<VehicleInspection> all = Stream.concat(Stream.of(first), rest).onClose(records::close);

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(outputStream -> writeDocumentsToOutputStream(outputStream, all));
    }

    /**
     * Writes each record as one JSON line (NDJSON). Every line ends with a newline, including the last.
     * The stream is always closed, even if the client disconnects.
     */
    private void writeDocumentsToOutputStream(OutputStream outputStream, Stream<VehicleInspection> recordStream) {
        try (Stream<VehicleInspection> closeable = recordStream;
             BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream)) {
            for (VehicleInspection record : (Iterable<VehicleInspection>) closeable::iterator) {
                bufferedOutputStream.write(objectMapper.writeValueAsBytes(record));
                bufferedOutputStream.write('\n');
            }
        } catch (IOException e) {
            // Usually the client has gone away; nothing more can be sent.
            LOG.warn("Streaming ended early (client disconnect or I/O error): {}", e.getMessage());
        } catch (RuntimeException e) {
            // Failure after the response has started; the status cannot change, so log and truncate.
            LOG.error("Streaming failed after response started; body is truncated", e);
        }
    }
}
