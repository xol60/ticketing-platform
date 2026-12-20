package com.ticketing.order.controller;

import com.ticketing.common.exception.GlobalExceptionHandler;
import com.ticketing.order.dto.response.OrderResponse;
import com.ticketing.order.service.OrderService;
import com.ticketing.order.sse.OrderSseRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.NoSuchElementException;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("OrderController — a user reads only their own orders")
class OrderControllerOwnershipTest {

    private final OrderService orderService = mock(OrderService.class);
    private MockMvc http;

    @BeforeEach
    void setUp() {
        http = MockMvcBuilders
                .standaloneSetup(new OrderController(orderService, mock(OrderSseRegistry.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        OrderResponse annsOrder = OrderResponse.builder()
                .id("order-1").userId("ann").paymentReference("PAY-SECRET").build();
        when(orderService.getOrder("order-1")).thenReturn(annsOrder);
        when(orderService.getOrder("no-such-order"))
                .thenThrow(new NoSuchElementException("Order not found: no-such-order"));
        when(orderService.getOrdersByUser("ann")).thenReturn(List.of(annsOrder));
        when(orderService.getOrdersByUser("bob")).thenReturn(List.of());
    }

    @Test
    @DisplayName("the owner sees the order")
    void owner_sees_the_order() throws Exception {
        http.perform(get("/api/orders/order-1").header("X-User-Id", "ann"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value("order-1"));
    }

    @Test
    @DisplayName("someone else's order looks exactly like one that does not exist")
    void other_users_order_is_not_found() throws Exception {
        http.perform(get("/api/orders/order-1").header("X-User-Id", "bob"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Order not found: order-1"))
                .andExpect(content().string(not(containsString("PAY-SECRET"))));

        http.perform(get("/api/orders/no-such-order").header("X-User-Id", "bob"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Order not found: no-such-order"));
    }

    @Test
    @DisplayName("the list needs no userId parameter — this is how the UI calls it")
    void list_returns_the_callers_orders() throws Exception {
        http.perform(get("/api/orders").header("X-User-Id", "ann"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    @DisplayName("a userId parameter cannot select another user's list")
    void list_ignores_a_userId_parameter() throws Exception {
        http.perform(get("/api/orders").param("userId", "ann").header("X-User-Id", "bob"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }
}
