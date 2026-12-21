package com.tomato.live.web;

import com.tomato.live.service.EvalActorService;
import com.tomato.live.web.dto.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval Hooks", description = "Evaluation actor provisioning (gated by ENABLE_EVAL_HOOKS)")
public class EvalController {
    private final EvalActorService evalActorService;

    public EvalController(EvalActorService evalActorService) {
        this.evalActorService = evalActorService;
    }

    @PostMapping("/actors")
    @Operation(summary = "Create evaluation riders, restaurants, and customers with JWT tokens")
    public Dtos.EvalActorsResponse createActors(@Valid @RequestBody Dtos.EvalActorsRequest req) {
        return evalActorService.createActors(req);
    }
}
