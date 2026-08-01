-- This script runs automatically when the MySQL container is first initialized
-- (mounted into /docker-entrypoint-initdb.d/). It provisions the three
-- schemas used by the auth, product, and order microservices, and grants
-- the shared application user full privileges on each.

CREATE DATABASE IF NOT EXISTS auth_db CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS product_db CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS order_db CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

-- Create the shared application user (used by all three services) and
-- grant it privileges on each schema individually.
CREATE USER IF NOT EXISTS 'ecommerce_user'@'%' IDENTIFIED BY 'ecommerce_pass';

GRANT ALL PRIVILEGES ON auth_db.* TO 'ecommerce_user'@'%';
GRANT ALL PRIVILEGES ON product_db.* TO 'ecommerce_user'@'%';
GRANT ALL PRIVILEGES ON order_db.* TO 'ecommerce_user'@'%';

FLUSH PRIVILEGES;
