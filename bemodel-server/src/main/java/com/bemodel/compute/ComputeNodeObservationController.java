package com.bemodel.compute;

import com.bemodel.common.Result;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("compute")
final class ComputeNodeObservationController {
    static final String PATH = "/api/compute/node-observations";
    private final ComputeNodeObservationService observations;

    ComputeNodeObservationController(ComputeNodeObservationService observations) {
        this.observations = observations;
    }

    @PostMapping(PATH)
    @ComputeAccess(ComputeOperation.NODE_OBSERVATION_INGEST)
    Result<ComputeNodeObservationService.Receipt> ingest(@RequestBody(required = false) JsonNode body) {
        return Result.ok(observations.ingest(body));
    }
}
