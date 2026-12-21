package com.tomato.live.web;

import com.tomato.live.error.ApiException;
import com.tomato.live.security.ActorPrincipal;
import com.tomato.live.service.AiSupportService;
import com.tomato.live.web.dto.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@Tag(name = "AI Support & Ops", description = "Tool-grounded customer support and ops delay classification")
public class SupportController {
    private final AiSupportService aiSupportService;

    public SupportController(AiSupportService aiSupportService) {
        this.aiSupportService = aiSupportService;
    }

    @PostMapping("/api/support/ask")
    @Operation(summary = "Answer order questions strictly from real order/location/dispatch tool calls")
    public Dtos.SupportAskResponse ask(@Valid @RequestBody Dtos.SupportAskRequest req,
                                       @AuthenticationPrincipal ActorPrincipal principal) {
        return aiSupportService.ask(req, principal);
    }

    @GetMapping("/api/ops/delays")
    @Operation(summary = "Classify delay reasons across active orders for ops (admin only)")
    public Map<String, Object> opsDelays(@AuthenticationPrincipal ActorPrincipal principal) {
        if (!principal.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Admin role required for ops delay feed");
        }
        List<Map<String, Object>> delays = aiSupportService.classifyActiveDelaysForOps();
        return Map.of("count", delays.size(), "orders", delays);
    }
}
