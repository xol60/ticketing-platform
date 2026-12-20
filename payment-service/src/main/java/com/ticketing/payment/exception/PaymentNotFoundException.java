package com.ticketing.payment.exception;

import com.ticketing.common.exception.ErrorCode;
import com.ticketing.common.exception.TicketingException;

public class PaymentNotFoundException extends TicketingException {

    public PaymentNotFoundException(String orderId) {
        super(ErrorCode.PAYMENT_NOT_FOUND, "Payment not found for orderId: " + orderId);
    }
}
