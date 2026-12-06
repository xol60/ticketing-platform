package com.ticketing.order.service;

import com.ticketing.order.domain.model.Order;
import com.ticketing.order.domain.model.OrderStatus;
import com.ticketing.order.domain.repository.OrderRepository;
import com.ticketing.order.dto.request.CreateOrderRequest;
import com.ticketing.order.dto.response.OrderResponse;
import com.ticketing.order.kafka.OrderEventPublisher;
import com.ticketing.order.mapper.OrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * The database part of placing an order: insert the PENDING row and announce
 * it on order.created, in one short transaction.
 *
 * <p>{@link OrderService#createOrder} calls this only after the guard calls
 * have answered. A transaction holds a pooled connection from its start to its
 * end; when it was opened around the guard calls, every request held a
 * connection for their whole wait, and at 100 orders/s the master pool (10)
 * ran out (load run 7).
 *
 * <p>Why a bean of its own:
 * <ul>
 *   <li>Spring applies {@code @Transactional} to calls that come in through the
 *       bean's proxy. A call from one method of OrderService to another skips
 *       the proxy and would run with no transaction at all.</li>
 *   <li>Not a {@code TransactionTemplate}: {@link com.ticketing.order.config.ReplicationConsistencyAspect}
 *       runs on {@code @Transactional} methods only, and after a write it sends
 *       the buyer's reads to master for 5 s. A template would open the same
 *       transaction without that, and the buyer's next read of the new order
 *       could go to a replica that does not have the row yet.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderWriter {

    private final OrderRepository     orderRepository;
    private final OrderMapper         orderMapper;
    private final OrderEventPublisher eventPublisher;

    @Transactional
    public OrderResponse createPending(String userId, String traceId, CreateOrderRequest request) {
        String orderId = UUID.randomUUID().toString();
        String sagaId  = UUID.randomUUID().toString();

        // Capture wall-clock time BEFORE save so it matches the price-history window the
        // user was seeing. @CreationTimestamp is populated by Hibernate during flush (after
        // the transaction commits), not synchronously inside save() — reading order.getCreatedAt()
        // here would return null and break the point-in-time price validation in pricing-service.
        Instant orderCreatedAt = Instant.now();

        var order = Order.builder()
                .id(orderId)
                .userId(userId)
                .ticketId(request.getTicketId())
                .sagaId(sagaId)
                .status(OrderStatus.PENDING)
                .requestedPrice(request.getRequestedPrice())
                .build();

        orderRepository.save(order);
        log.info("Created order orderId={} userId={} ticketId={} sagaId={} traceId={}",
                orderId, userId, request.getTicketId(), sagaId, traceId);

        // Pass orderCreatedAt (wall-clock stamped) and userPrice for point-in-time price validation
        eventPublisher.publishOrderCreated(
                traceId, sagaId, orderId, userId,
                request.getTicketId(), request.getRequestedPrice(),
                orderCreatedAt);

        return orderMapper.toResponse(order);
    }
}
