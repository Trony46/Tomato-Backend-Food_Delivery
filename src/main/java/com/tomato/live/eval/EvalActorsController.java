package com.tomato.live.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ActivityTracker;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.riders.RiderLocationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Automated evaluation test hook.
 * ONLY registered when ENABLE_EVAL_HOOKS=true (returns 404 otherwise).
 * Uses UUID-suffixed synthetic emails so repeated calls never collide.
 */
@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "tomato.eval-hooks-enabled", havingValue = "true")
@Tag(name = "Eval Hooks")
public class EvalActorsController {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final JwtService jwtService;
    private final RiderLocationService locationService;
    private final ActivityTracker activityTracker;

    public EvalActorsController(JdbcTemplate jdbc,
                                PasswordEncoder encoder,
                                JwtService jwtService,
                                RiderLocationService locationService,
                                ActivityTracker activityTracker) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.jwtService = jwtService;
        this.locationService = locationService;
        this.activityTracker = activityTracker;
    }

    public record NearLocation(double lat, double lng) {}

    public record ActorsRequest(
            @Min(0) @Max(500) int riders,
            @Min(0) @Max(100) int restaurants,
            @Min(0) @Max(500) int customers,
            NearLocation near,
            @JsonProperty("rider_capacity") @Min(1) @Max(5) Integer riderCapacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}
    public record SimpleActor(UUID id, String token) {}
    public record ActorsResponse(List<RiderActor> riders, List<SimpleActor> restaurants, List<SimpleActor> customers) {}

    @PostMapping("/actors")
    @SecurityRequirements
    @Transactional
    @Operation(summary = "Seed riders, restaurants, and customers near a coordinate (eval hook)")
    public ActorsResponse seedActors(@Valid @RequestBody ActorsRequest req) {
        double baseLat = req.near() != null ? req.near().lat() : 12.9716;
        double baseLng = req.near() != null ? req.near().lng() : 77.5946;
        int cap = req.riderCapacity() != null ? req.riderCapacity() : 2;
        String dummyHash = encoder.encode("eval-pass-" + UUID.randomUUID());

        List<RiderActor> riderActors = new ArrayList<>();
        for (int i = 0; i < req.riders(); i++) {
            UUID id = UUID.randomUUID();
            String name = "Eval Rider " + (i + 1);
            String email = "eval-rider-" + id + "@tomato.local";
            // Small deterministic jitter (~50m to 450m) so nearest-rider ranking behaves realistically
            double angle = (i * 137.5) * Math.PI / 180.0;
            double offsetDeg = 0.0004 + (i % 10) * 0.0004;
            double rLat = baseLat + Math.cos(angle) * offsetDeg;
            double rLng = baseLng + Math.sin(angle) * offsetDeg;

            jdbc.update("INSERT INTO users (id, email, password_hash, name, role) VALUES (?, ?, ?, ?, 'RIDER')",
                    id, email, dummyHash, name);
            jdbc.update("""
                    INSERT INTO riders (id, name, capacity, active_load, reserved_load, is_online, last_lat, last_lng, last_seen_at, avg_speed_mps)
                    VALUES (?, ?, ?, 0, 0, TRUE, ?, ?, NOW(), ?)
                    """, id, name, cap, rLat, rLng, GeoUtils.DEFAULT_SPEED_MPS);
            locationService.seedRiderInRedis(id, rLat, rLng, GeoUtils.DEFAULT_SPEED_MPS);

            String token = jwtService.issueToken(id, Role.RIDER, name);
            riderActors.add(new RiderActor(id, token, cap));
        }

        List<SimpleActor> restActors = new ArrayList<>();
        for (int i = 0; i < req.restaurants(); i++) {
            UUID id = UUID.randomUUID();
            String name = "Eval Restaurant " + (i + 1);
            String email = "eval-rest-" + id + "@tomato.local";
            jdbc.update("INSERT INTO users (id, email, password_hash, name, role) VALUES (?, ?, ?, ?, 'RESTAURANT')",
                    id, email, dummyHash, name);
            jdbc.update("INSERT INTO restaurants (id, name, lat, lng, is_open) VALUES (?, ?, ?, ?, TRUE)",
                    id, name, baseLat, baseLng);
            String token = jwtService.issueToken(id, Role.RESTAURANT, name);
            restActors.add(new SimpleActor(id, token));
        }

        List<SimpleActor> custActors = new ArrayList<>();
        for (int i = 0; i < req.customers(); i++) {
            UUID id = UUID.randomUUID();
            String name = "Eval Customer " + (i + 1);
            String email = "eval-cust-" + id + "@tomato.local";
            jdbc.update("INSERT INTO users (id, email, password_hash, name, role) VALUES (?, ?, ?, ?, 'CUSTOMER')",
                    id, email, dummyHash, name);
            String token = jwtService.issueToken(id, Role.CUSTOMER, name);
            custActors.add(new SimpleActor(id, token));
        }

        activityTracker.touch();
        return new ActorsResponse(riderActors, restActors, custActors);
    }
}
