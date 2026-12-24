package com.tomato.live;

import com.tomato.live.orders.OrderStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderStatusTest {

    @Test
    void allowsHappyPathTransitions() {
        assertTrue(OrderStatus.PLACED.canTransitionTo(OrderStatus.ACCEPTED));
        assertTrue(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.READY));
        assertTrue(OrderStatus.READY.canTransitionTo(OrderStatus.PICKED_UP));
        assertTrue(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.DELIVERED));
    }

    @Test
    void allowsLegalCancellationsOnlyBeforePickup() {
        assertTrue(OrderStatus.PLACED.canTransitionTo(OrderStatus.CANCELLED));
        assertTrue(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.CANCELLED));
        assertTrue(OrderStatus.READY.canTransitionTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.DELIVERED.canTransitionTo(OrderStatus.CANCELLED));
    }

    @Test
    void rejectsSkippedOrBackwardTransitions() {
        assertFalse(OrderStatus.PLACED.canTransitionTo(OrderStatus.READY));
        assertFalse(OrderStatus.PLACED.canTransitionTo(OrderStatus.PICKED_UP));
        assertFalse(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.DELIVERED));
        assertFalse(OrderStatus.READY.canTransitionTo(OrderStatus.ACCEPTED));
        assertFalse(OrderStatus.DELIVERED.canTransitionTo(OrderStatus.PLACED));
        assertFalse(OrderStatus.CANCELLED.canTransitionTo(OrderStatus.ACCEPTED));
    }
}
