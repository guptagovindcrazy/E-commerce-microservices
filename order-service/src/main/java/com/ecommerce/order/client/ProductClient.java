package com.ecommerce.order.client;

import com.ecommerce.order.dto.ProductDto;
import com.ecommerce.order.exception.CustomExceptions;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

@Component
@RequiredArgsConstructor
@Slf4j
public class ProductClient {

    private final WebClient productServiceWebClient;

    /**
     * Fetches product details from product-service. The caller's bearer token is
     * forwarded so product-service can apply its own authorization rules consistently.
     */
    public ProductDto getProductById(Long productId, String bearerToken) {
        try {
            return productServiceWebClient.get()
                    .uri("/api/products/{id}", productId)
                    .header("Authorization", bearerToken)
                    .retrieve()
                    .onStatus(HttpStatusCode::is4xxClientError, response -> {
                        if (response.statusCode().value() == 404) {
                            return Mono.error(new CustomExceptions.ProductNotFoundException(
                                    "Product not found with id: " + productId));
                        }
                        return Mono.error(new CustomExceptions.ProductServiceException(
                                "Product service returned client error: " + response.statusCode()));
                    })
                    .onStatus(HttpStatusCode::is5xxServerError, response -> Mono.error(
                            new CustomExceptions.ProductServiceException(
                                    "Product service is currently unavailable")))
                    .bodyToMono(ProductDto.class)
                    .block();
        } catch (WebClientResponseException ex) {
            log.error("Error calling product-service for productId={}: {}", productId, ex.getMessage());
            throw new CustomExceptions.ProductServiceException("Failed to fetch product: " + ex.getMessage());
        }
    }

    /**
     * Decrements stock on product-service after a successful payment.
     */
    public void reduceStock(Long productId, Integer quantity, String bearerToken) {
        try {
            productServiceWebClient.patch()
                    .uri("/api/products/{id}/stock", productId)
                    .header("Authorization", bearerToken)
                    .bodyValue(new StockUpdatePayload(quantity))
                    .retrieve()
                    .onStatus(HttpStatusCode::is4xxClientError, response -> {
                        if (response.statusCode().value() == 409) {
                            return Mono.error(new CustomExceptions.InsufficientStockException(
                                    "Insufficient stock for productId: " + productId));
                        }
                        return Mono.error(new CustomExceptions.ProductServiceException(
                                "Product service returned client error while reducing stock"));
                    })
                    .onStatus(HttpStatusCode::is5xxServerError, response -> Mono.error(
                            new CustomExceptions.ProductServiceException(
                                    "Product service is currently unavailable")))
                    .toBodilessEntity()
                    .block();
        } catch (WebClientResponseException ex) {
            log.error("Error reducing stock for productId={}: {}", productId, ex.getMessage());
            throw new CustomExceptions.ProductServiceException("Failed to reduce stock: " + ex.getMessage());
        }
    }

    private record StockUpdatePayload(Integer quantity) {
    }
}
