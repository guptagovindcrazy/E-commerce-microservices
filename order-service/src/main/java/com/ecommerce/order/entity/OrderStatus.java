package com.ecommerce.order.entity;

public enum OrderStatus {
    PENDING,            // Order created, awaiting payment
    PAYMENT_PROCESSING, // PaymentIntent created, awaiting confirmation
    PAID,               // Payment succeeded
    FAILED,             // Payment failed
    CANCELLED,          // Order cancelled by user/admin
    SHIPPED,
    DELIVERED,
    REFUNDED
}
