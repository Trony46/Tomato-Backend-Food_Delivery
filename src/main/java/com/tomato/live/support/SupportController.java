package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/support")
@Tag(name = "AI Support")
public class SupportController {
    private final GeminiSupportService supportService;

    public SupportController(GeminiSupportService supportService) {
        this.supportService = supportService;
    }

    public record AskRequest(
            @JsonProperty("order_id") String orderId,
            @NotBlank String question
    ) {}

    @PostMapping("/ask")
    @Operation(summary = "Ask grounded AI support ('where is my order?' / 'why is it late?') using real tool calls")
    public Map<String, Object> ask(@Valid @RequestBody AskRequest req) {
        return supportService.ask(req.question(), req.orderId(), SecurityUtils.requireUser());
    }
}
