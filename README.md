# E-Commerce Microservices Platform

A production-shaped, three-service e-commerce backend built with **Java 17**, **Spring Boot 3.3**, **MySQL 8**, **Spring Security + JWT**, and the **Stripe Java SDK**, fully containerized with **Docker Compose** and deployable to a single **AWS EC2** instance.

## 1. Architecture Overview

```
                         ┌──────────────────────┐
                         │        Client         │
                         │ (Web / Mobile / Postman) │
                         └───────────┬───────────┘
                                     │ HTTPS
        ┌────────────────────────────┼────────────────────────────┐
        │                            │                             │
        ▼                            ▼                             ▼
┌───────────────┐          ┌──────────────────┐          ┌──────────────────┐
│  auth-service  │          │ product-service   │          │  order-service    │
│  :8081         │          │  :8082            │          │  :8083            │
│                │          │                    │          │                    │
│ Register/Login │          │ Product CRUD       │          │ Checkout & Payments│
│ JWT issuance   │◄─────────┤ Public catalog     │◄─────────┤ Stripe PaymentIntent│
│ BCrypt hashing │  verify  │ Admin-only writes  │  fetch    │ WebClient → product │
└───────┬────────┘  (shared │                    │  product  │ Order history      │
        │            secret)└─────────┬──────────┘  details  └─────────┬──────────┘
        │                             │                                │
        ▼                             ▼                                ▼
  ┌───────────┐                ┌────────────┐                  ┌────────────┐
  │  auth_db   │                │ product_db  │                  │  order_db   │
  └───────────┘                └────────────┘                  └────────────┘
                          (single MySQL 8 container, 3 schemas)
```

**Inter-service communication:**
- All three services share the same `JWT_SECRET` (HS256). `product-service` and `order-service` verify tokens **locally** (stateless, no network call) using `io.jsonwebtoken`. `auth-service` additionally exposes `POST /api/auth/validate` for services that prefer centralized verification.
- `order-service` calls `product-service` via a non-blocking **Spring WebClient** (`ProductClient`) to fetch live product price/stock and to decrement stock after a successful `PaymentIntent` creation. The caller's original `Authorization` header is forwarded so `product-service` enforces its own rules consistently.

## 2. Project Structure

```
ecommerce-platform/
├── auth-service/
│   ├── src/main/java/com/ecommerce/auth/
│   │   ├── entity/          User, Role
│   │   ├── repository/      UserRepository
│   │   ├── security/        JwtUtil, JwtAuthenticationFilter, SecurityConfig, CustomUserDetailsService
│   │   ├── dto/              RegisterRequest, LoginRequest, AuthResponse, TokenValidationResponse
│   │   ├── service/          AuthService
│   │   ├── controller/       AuthController
│   │   └── exception/        CustomExceptions, GlobalExceptionHandler
│   ├── src/main/resources/application.yml
│   ├── pom.xml
│   └── Dockerfile
├── product-service/
│   ├── src/main/java/com/ecommerce/product/
│   │   ├── entity/           Product
│   │   ├── repository/       ProductRepository
│   │   ├── security/         JwtUtil, JwtAuthenticationFilter, SecurityConfig
│   │   ├── dto/               ProductRequest, ProductResponse, StockUpdateRequest
│   │   ├── service/           ProductService
│   │   ├── controller/        ProductController
│   │   └── exception/         CustomExceptions, GlobalExceptionHandler
│   ├── src/main/resources/application.yml
│   ├── pom.xml
│   └── Dockerfile
├── order-service/
│   ├── src/main/java/com/ecommerce/order/
│   │   ├── entity/            Order, OrderItem, OrderStatus
│   │   ├── repository/        OrderRepository
│   │   ├── security/          JwtUtil, JwtAuthenticationFilter, SecurityConfig, UserPrincipal
│   │   ├── client/             ProductClient (WebClient)
│   │   ├── config/             StripeConfig, WebClientConfig
│   │   ├── dto/                 CheckoutRequest, OrderResponse, ProductDto, PaymentConfirmationRequest
│   │   ├── service/             OrderService
│   │   ├── controller/          OrderController
│   │   └── exception/           CustomExceptions, GlobalExceptionHandler
│   ├── src/main/resources/application.yml
│   ├── pom.xml
│   └── Dockerfile
├── init-db/
│   └── init-databases.sql     # creates auth_db / product_db / order_db + app user
├── docker-compose.yml
├── deploy.sh                   # EC2 bootstrap script (Ubuntu & Amazon Linux)
├── .env.example
└── .gitignore
```

## 3. Running Locally with Docker Compose

```bash
cp .env.example .env
# Edit .env: set STRIPE_SECRET_KEY, STRIPE_WEBHOOK_SECRET, and a real JWT_SECRET
#   openssl rand -hex 32   # generates a suitable JWT_SECRET

docker compose up -d --build

# Tail logs
docker compose logs -f order-service

# Tear down (keep data)
docker compose down

# Tear down and wipe MySQL volume
docker compose down -v
```

Services will be reachable at:
| Service           | URL                     |
|--------------------|--------------------------|
| Auth Service        | http://localhost:8081     |
| Product Service     | http://localhost:8082     |
| Order Service       | http://localhost:8083     |
| MySQL               | localhost:3306             |

## 4. API Walkthrough

### Register & Login (auth-service)
```bash
curl -X POST http://localhost:8081/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"username":"jdoe","email":"jdoe@example.com","password":"SuperSecret1","fullName":"John Doe"}'

curl -X POST http://localhost:8081/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"jdoe","password":"SuperSecret1"}'
# => { "token": "<JWT>", "tokenType": "Bearer", ... }
```
New users get `ROLE_USER`. To create an admin for catalog management, register normally then promote the row's `role` column to `ROLE_ADMIN` directly in `auth_db.users` (or add an internal admin-provisioning endpoint before going to production).

### Manage Products (product-service — admin only for writes)
```bash
TOKEN="<admin JWT>"

curl -X POST http://localhost:8082/api/products \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"name":"Wireless Mouse","sku":"WM-1001","price":29.99,"stockQuantity":100,"category":"Electronics"}'

curl http://localhost:8082/api/products?page=0&size=20   # public, no auth required
curl http://localhost:8082/api/products/1                 # public
```

### Checkout & Pay (order-service, uses Stripe)
```bash
TOKEN="<user JWT>"

curl -X POST http://localhost:8083/api/orders/checkout \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{
    "items":[{"productId":1,"quantity":2}],
    "shippingAddress":"123 Main St, Springfield"
  }'
# => { "id": 7, "status": "PAYMENT_PROCESSING", "stripeClientSecret": "pi_..._secret_...", ... }
```
The frontend uses `stripeClientSecret` with `stripe.js` / `Stripe Elements` to collect card details and confirm the `PaymentIntent` client-side. Configure a webhook in the Stripe Dashboard pointing at:
```
POST https://<your-domain>/api/orders/webhook/stripe
```
so `order-service` receives `payment_intent.succeeded` / `payment_intent.payment_failed` events and updates order status automatically, independent of the client.

```bash
curl http://localhost:8083/api/orders/my-orders -H "Authorization: Bearer $TOKEN"
curl -X POST http://localhost:8083/api/orders/5/cancel -H "Authorization: Bearer $TOKEN"
```

## 5. AWS EC2 Deployment

1. Launch an EC2 instance (Ubuntu 22.04 LTS or Amazon Linux 2023, t3.medium or larger recommended for a 3-service + MySQL stack).
2. Open inbound ports **22, 8081, 8082, 8083** (and 3306 only if you need external DB access) in the Security Group.
3. Either:
   - **User Data**: paste the contents of `deploy.sh` into the "User data" field at launch (set `REPO_URL`, `JWT_SECRET`, `STRIPE_SECRET_KEY`, `STRIPE_WEBHOOK_SECRET` as environment variables at the top, or edit `/opt/ecommerce-platform/.env` after boot), **or**
   - **SSH in manually**:
     ```bash
     scp deploy.sh ubuntu@<ec2-ip>:~/
     ssh ubuntu@<ec2-ip>
     export REPO_URL=https://github.com/your-org/ecommerce-platform.git
     export JWT_SECRET=$(openssl rand -hex 32)
     export STRIPE_SECRET_KEY=sk_live_...
     export STRIPE_WEBHOOK_SECRET=whsec_...
     sudo -E bash deploy.sh
     ```
4. The script installs Docker + Compose, clones the repo, writes `.env`, and runs `docker compose up -d --build`.
5. Put a reverse proxy / load balancer (e.g. an ALB or Nginx with TLS) in front of the three ports for a real production deployment — the services here listen on plain HTTP internally, as is typical behind a proxy.

## 6. Security Notes for Going to Production
- Rotate `JWT_SECRET` and Stripe keys out of `.env` files and into a secrets manager (AWS Secrets Manager / Parameter Store) for real deployments; `deploy.sh` and `docker-compose.yml` read them from environment variables, so wiring in a secrets manager is a drop-in change.
- The stock-decrement-after-PaymentIntent-creation flow in `OrderService.checkout` is simplified for clarity; a production system should reserve stock atomically and reconcile it via the Stripe webhook (`payment_intent.succeeded` vs `payment_intent.payment_failed`) rather than decrementing immediately.
- `ddl-auto: update` is convenient for this exercise; use versioned migrations (Flyway/Liquibase) in production.
