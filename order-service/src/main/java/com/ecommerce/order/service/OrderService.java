package com.ecommerce.order.service;

import com.ecommerce.order.client.ProductClient;
import com.ecommerce.order.config.StripeConfig;
import com.ecommerce.order.dto.CheckoutRequest;
import com.ecommerce.order.dto.OrderResponse;
import com.ecommerce.order.dto.ProductDto;
import com.ecommerce.order.entity.Order;
import com.ecommerce.order.entity.OrderItem;
import com.ecommerce.order.entity.OrderStatus;
import com.ecommerce.order.exception.CustomExceptions;
import com.ecommerce.order.repository.OrderRepository;
import com.ecommerce.order.security.UserPrincipal;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.param.PaymentIntentCreateParams;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderService {

    private final OrderRepository orderRepository;
    private final ProductClient productClient;
    private final StripeConfig stripeConfig;

    /**
     * Validates the cart against product-service, computes the total, persists a
     * PENDING order, then creates a Stripe PaymentIntent for that amount and
     * returns the client_secret needed by the frontend to complete payment.
     */
    @Transactional
    public OrderResponse checkout(CheckoutRequest request, UserPrincipal principal, String bearerToken) {

        Order order = Order.builder()
                .userId(principal.getUserId())
                .username(principal.getUsername())
                .shippingAddress(request.getShippingAddress())
                .status(OrderStatus.PENDING)
                .totalAmount(BigDecimal.ZERO)
                .build();

        BigDecimal total = BigDecimal.ZERO;

        for (CheckoutRequest.CartItemRequest cartItem : request.getItems()) {
            ProductDto product = productClient.getProductById(cartItem.getProductId(), bearerToken);

            if (!product.isActive()) {
                throw new CustomExceptions.ProductNotFoundException(
                        "Product is no longer available: " + product.getName());
            }
            if (product.getStockQuantity() < cartItem.getQuantity()) {
                throw new CustomExceptions.InsufficientStockException(
                        "Insufficient stock for '" + product.getName() + "'. Available: "
                                + product.getStockQuantity() + ", Requested: " + cartItem.getQuantity());
            }

            BigDecimal subtotal = product.getPrice().multiply(BigDecimal.valueOf(cartItem.getQuantity()));
            total = total.add(subtotal);

            OrderItem item = OrderItem.builder()
                    .productId(product.getId())
                    .productName(product.getName())
                    .unitPrice(product.getPrice())
                    .quantity(cartItem.getQuantity())
                    .subtotal(subtotal)
                    .build();

            order.addItem(item);
        }

        order.setTotalAmount(total);
        Order savedOrder = orderRepository.save(order);

        // Create the Stripe PaymentIntent for the computed total
        try {
            long amountInSmallestUnit = total.multiply(BigDecimal.valueOf(100)).longValueExact();

            Map<String, String> metadata = new HashMap<>();
            metadata.put("orderId", String.valueOf(savedOrder.getId()));
            metadata.put("userId", String.valueOf(principal.getUserId()));
            metadata.put("username", principal.getUsername());

            PaymentIntentCreateParams params = PaymentIntentCreateParams.builder()
                    .setAmount(amountInSmallestUnit)
                    .setCurrency(stripeConfig.getCurrency())
                    .setAutomaticPaymentMethods(
                            PaymentIntentCreateParams.AutomaticPaymentMethods.builder()
                                    .setEnabled(true)
                                    .build()
                    )
                    .putAllMetadata(metadata)
                    .setDescription("Order #" + savedOrder.getId() + " for user " + principal.getUsername())
                    .build();

            PaymentIntent paymentIntent = PaymentIntent.create(params);

            savedOrder.setStripePaymentIntentId(paymentIntent.getId());
            savedOrder.setStripeClientSecret(paymentIntent.getClientSecret());
            savedOrder.setStatus(OrderStatus.PAYMENT_PROCESSING);

            orderRepository.save(savedOrder);

        } catch (StripeException ex) {
            log.error("Stripe PaymentIntent creation failed for order {}: {}", savedOrder.getId(), ex.getMessage());
            savedOrder.setStatus(OrderStatus.FAILED);
            orderRepository.save(savedOrder);
            throw new CustomExceptions.PaymentProcessingException(
                    "Failed to initiate payment with Stripe: " + ex.getMessage(), ex);
        }

        // Reduce stock for each item now that the PaymentIntent has been created.
        // (In a production system this would typically be deferred to webhook
        // confirmation or handled via a reservation/compensation pattern.)
        for (OrderItem item : savedOrder.getItems()) {
            productClient.reduceStock(item.getProductId(), item.getQuantity(), bearerToken);
        }

        return toResponse(savedOrder);
    }

    /**
     * Called after the client confirms payment on the frontend (or via the Stripe webhook)
     * to sync the local order status with the actual PaymentIntent status.
     */
    @Transactional
    public OrderResponse confirmPayment(String paymentIntentId) {
        Order order = orderRepository.findByStripePaymentIntentId(paymentIntentId)
                .orElseThrow(() -> new CustomExceptions.OrderNotFoundException(
                        "No order found for PaymentIntent: " + paymentIntentId));

        try {
            PaymentIntent paymentIntent = PaymentIntent.retrieve(paymentIntentId);

            switch (paymentIntent.getStatus()) {
                case "succeeded" -> order.setStatus(OrderStatus.PAID);
                case "requires_payment_method", "canceled" -> order.setStatus(OrderStatus.FAILED);
                default -> order.setStatus(OrderStatus.PAYMENT_PROCESSING);
            }

            orderRepository.save(order);
        } catch (StripeException ex) {
            log.error("Failed to retrieve PaymentIntent {}: {}", paymentIntentId, ex.getMessage());
            throw new CustomExceptions.PaymentProcessingException(
                    "Failed to verify payment status with Stripe: " + ex.getMessage(), ex);
        }

        return toResponse(order);
    }

    /**
     * Applies a status update coming from an authenticated Stripe webhook event.
     */
    @Transactional
    public void applyWebhookStatusUpdate(String paymentIntentId, OrderStatus newStatus) {
        orderRepository.findByStripePaymentIntentId(paymentIntentId).ifPresentOrElse(order -> {
            order.setStatus(newStatus);
            orderRepository.save(order);
            log.info("Order {} status updated to {} via Stripe webhook", order.getId(), newStatus);
        }, () -> log.warn("Received webhook for unknown PaymentIntent: {}", paymentIntentId));
    }

    public OrderResponse getOrderById(Long orderId, UserPrincipal principal) {
        Order order = resolveOrderForUser(orderId, principal);
        return toResponse(order);
    }

    public Page<OrderResponse> getOrdersForUser(Long userId, Pageable pageable) {
        return orderRepository.findByUserId(userId, pageable).map(this::toResponse);
    }

    public Page<OrderResponse> getAllOrders(Pageable pageable) {
        return orderRepository.findAll(pageable).map(this::toResponse);
    }

    @Transactional
    public OrderResponse cancelOrder(Long orderId, UserPrincipal principal) {
        Order order = resolveOrderForUser(orderId, principal);

        if (order.getStatus() == OrderStatus.PAID || order.getStatus() == OrderStatus.SHIPPED
                || order.getStatus() == OrderStatus.DELIVERED) {
            throw new CustomExceptions.PaymentProcessingException(
                    "Cannot cancel an order that has already been paid, shipped, or delivered");
        }

        try {
            if (order.getStripePaymentIntentId() != null) {
                PaymentIntent paymentIntent = PaymentIntent.retrieve(order.getStripePaymentIntentId());
                if (!"succeeded".equals(paymentIntent.getStatus()) && !"canceled".equals(paymentIntent.getStatus())) {
                    paymentIntent.cancel();
                }
            }
        } catch (StripeException ex) {
            log.warn("Could not cancel Stripe PaymentIntent for order {}: {}", orderId, ex.getMessage());
        }

        order.setStatus(OrderStatus.CANCELLED);
        orderRepository.save(order);
        return toResponse(order);
    }

    private Order resolveOrderForUser(Long orderId, UserPrincipal principal) {
        if ("ROLE_ADMIN".equals(principal.getRole())) {
            return orderRepository.findById(orderId)
                    .orElseThrow(() -> new CustomExceptions.OrderNotFoundException("Order not found: " + orderId));
        }
        return orderRepository.findByIdAndUserId(orderId, principal.getUserId())
                .orElseThrow(() -> new CustomExceptions.OrderNotFoundException(
                        "Order not found or does not belong to the current user: " + orderId));
    }

    private OrderResponse toResponse(Order order) {
        return OrderResponse.builder()
                .id(order.getId())
                .userId(order.getUserId())
                .username(order.getUsername())
                .totalAmount(order.getTotalAmount())
                .status(order.getStatus())
                .stripePaymentIntentId(order.getStripePaymentIntentId())
                .stripeClientSecret(order.getStripeClientSecret())
                .shippingAddress(order.getShippingAddress())
                .createdAt(order.getCreatedAt())
                .items(order.getItems().stream().map(item -> OrderResponse.OrderItemResponse.builder()
                        .productId(item.getProductId())
                        .productName(item.getProductName())
                        .unitPrice(item.getUnitPrice())
                        .quantity(item.getQuantity())
                        .subtotal(item.getSubtotal())
                        .build()).collect(Collectors.toList()))
                .build();
    }
}
