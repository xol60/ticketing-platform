package com.ticketing.payment.controller;

import com.ticketing.common.exception.GlobalExceptionHandler;
import com.ticketing.payment.domain.model.PaymentStatus;
import com.ticketing.payment.dto.response.PaymentResponse;
import com.ticketing.payment.exception.PaymentNotFoundException;
import com.ticketing.payment.service.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("PaymentController — a user reads only the payments of their own orders")
class PaymentControllerOwnershipTest {

    private final PaymentService paymentService = mock(PaymentService.class);
    private MockMvc http;

    @BeforeEach
    void setUp() {
        http = MockMvcBuilders
                .standaloneSetup(new PaymentController(paymentService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        when(paymentService.getPaymentByOrderId("order-1")).thenReturn(PaymentResponse.builder()
                .orderId("order-1").userId("ann")
                .status(PaymentStatus.SUCCESS).paymentReference("PAY-SECRET").build());
        when(paymentService.getPaymentByOrderId("no-such-order"))
                .thenThrow(new PaymentNotFoundException("no-such-order"));
    }

    @Test
    @DisplayName("the owner sees the payment and its status")
    void owner_sees_the_payment() throws Exception {
        http.perform(get("/api/payments/order-1").header("X-User-Id", "ann"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.paymentReference").value("PAY-SECRET"));
        http.perform(get("/api/payments/order-1/status").header("X-User-Id", "ann"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("SUCCESS"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/status"})
    @DisplayName("someone else's payment looks exactly like one that does not exist")
    void other_users_payment_is_not_found(String part) throws Exception {
        for (String orderId : new String[]{"order-1", "no-such-order"}) {
            http.perform(get("/api/payments/" + orderId + part).header("X-User-Id", "bob"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.message").value(
                            new PaymentNotFoundException(orderId).getMessage()))
                    .andExpect(content().string(not(containsString("SUCCESS"))))
                    .andExpect(content().string(not(containsString("PAY-SECRET"))));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/status"})
    @DisplayName("without a known caller nothing is shown")
    void no_caller_is_refused(String part) throws Exception {
        http.perform(get("/api/payments/order-1" + part))
                .andExpect(status().is4xxClientError())
                .andExpect(content().string(not(containsString("SUCCESS"))));
    }
}
