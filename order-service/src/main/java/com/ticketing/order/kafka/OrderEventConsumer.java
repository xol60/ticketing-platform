package com.ticketing.order.kafka;

import com.ticketing.common.events.*;
import com.ticketing.order.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Applies the saga's outcomes to the order: confirmed, failed, price changed, cancelled.
 *
 * <p>No try/catch here, on purpose. If applying an outcome fails, the exception
 * goes to the container's error handler ({@code KafkaConfig#orderOutcomeContainerFactory}),
 * which gives the same record to the listener again after a pause, for about a
 * minute, then logs it and skips it. The ack comes only after the outcome is applied.
 *
 * <p>Before, each listener caught the exception, logged it and did not ack. The
 * container took that as done and moved on, and the next record's ack committed
 * past the failed one: the outcome was lost and the order stayed PENDING (load
 * run 7, order e50d90a0).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderEventConsumer {

    private final OrderService orderService;

    @KafkaListener(topics = Topics.ORDER_CONFIRMED, groupId = "order-service",
                   containerFactory = "orderOutcomeContainerFactory")
    public void onOrderConfirmed(ConsumerRecord<String, DomainEvent> record, Acknowledgment ack) {
        if (record.value() instanceof OrderConfirmedEvent event) {
            log.info("OrderConfirmedEvent orderId={} sagaId={}", event.getOrderId(), event.getSagaId());
            orderService.handleConfirmed(event);
        }
        ack.acknowledge();
    }

    @KafkaListener(topics = Topics.ORDER_FAILED, groupId = "order-service",
                   containerFactory = "orderOutcomeContainerFactory")
    public void onOrderFailed(ConsumerRecord<String, DomainEvent> record, Acknowledgment ack) {
        if (record.value() instanceof OrderFailedEvent event) {
            log.info("OrderFailedEvent orderId={} reason={}", event.getOrderId(), event.getReason());
            orderService.handleFailed(event);
        }
        ack.acknowledge();
    }

    @KafkaListener(topics = Topics.ORDER_PRICE_CHANGED, groupId = "order-service",
                   containerFactory = "orderOutcomeContainerFactory")
    public void onOrderPriceChanged(ConsumerRecord<String, DomainEvent> record, Acknowledgment ack) {
        if (record.value() instanceof OrderPriceChangedEvent event) {
            log.info("OrderPriceChangedEvent orderId={} oldPrice={} newPrice={}",
                    event.getOrderId(), event.getOldPrice(), event.getNewPrice());
            orderService.handlePriceChanged(event);
        }
        ack.acknowledge();
    }

    @KafkaListener(topics = Topics.ORDER_CANCELLED, groupId = "order-service",
                   containerFactory = "orderOutcomeContainerFactory")
    public void onOrderCancelled(ConsumerRecord<String, DomainEvent> record, Acknowledgment ack) {
        if (record.value() instanceof OrderCancelledEvent event) {
            log.info("OrderCancelledEvent orderId={} reason={}", event.getOrderId(), event.getReason());
            orderService.handleCancelled(event);
        }
        ack.acknowledge();
    }
}
