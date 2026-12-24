package com.tomato.live.orders;

import com.tomato.live.auth.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders")
public class OrderController {
    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @Operation(summary = "Create an order idempotently (requires Idempotency-Key header)")
    public ResponseEntity<OrderDtos.OrderResponse> createOrder(
            @Parameter(description = "Unique idempotency key per logical order creation", required = true)
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OrderDtos.CreateOrderRequest req
    ) {
        var user = SecurityUtils.requireUser();
        OrderService.CreateResult result = orderService.createOrder(user, idempotencyKey, req);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotency-Replayed", String.valueOf(result.replayed()))
                .body(result.order());
    }

    @GetMapping
    @Operation(summary = "List orders visible to the authenticated user")
    public Map<String, List<OrderDtos.OrderResponse>> listOrders() {
        return Map.of("orders", orderService.listMyOrders(SecurityUtils.requireUser()));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get order details including status, total, payment status, rider location, and ETA")
    public OrderDtos.OrderResponse getOrder(@PathVariable UUID id) {
        return orderService.getOrderById(id, SecurityUtils.requireUser());
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Advance or cancel an order according to strict state machine and role rules")
    public OrderDtos.OrderResponse updateStatus(
            @PathVariable UUID id,
            @Valid @RequestBody OrderDtos.UpdateStatusRequest req
    ) {
        return orderService.updateStatus(id, req, SecurityUtils.requireUser());
    }
}
