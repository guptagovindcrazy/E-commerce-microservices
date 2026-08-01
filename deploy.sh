#!/usr/bin/env bash
# =============================================================================
# deploy.sh
#
# Bootstraps a fresh EC2 instance (Ubuntu 22.04 LTS or Amazon Linux 2), installs
# Docker + Docker Compose, pulls this repository, and starts the full
# E-Commerce Microservices Platform via docker-compose.yml.
#
# Usage:
#   1) As an EC2 "User Data" script when launching the instance, OR
#   2) SSH into a running instance and run: sudo bash deploy.sh
#
# Required environment variables (export before running, or edit the .env
# file created below after the first run):
#   REPO_URL              - Git URL of this project (e.g. https://github.com/you/ecommerce-platform.git)
#   JWT_SECRET             - 256-bit+ hex secret shared by all 3 services
#   STRIPE_SECRET_KEY      - Stripe secret API key (sk_live_... or sk_test_...)
#   STRIPE_WEBHOOK_SECRET   - Stripe webhook signing secret (whsec_...)
#   DB_USERNAME / DB_PASSWORD / MYSQL_ROOT_PASSWORD - optional overrides
# =============================================================================

set -euo pipefail

APP_DIR="/opt/ecommerce-platform"
REPO_URL="${REPO_URL:-https://github.com/your-org/ecommerce-platform.git}"
LOG_FILE="/var/log/ecommerce-deploy.log"

log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] $*" | tee -a "$LOG_FILE"
}

detect_os() {
    if [ -f /etc/os-release ]; then
        # shellcheck disable=SC1091
        . /etc/os-release
        echo "$ID"
    else
        echo "unknown"
    fi
}

install_docker_ubuntu() {
    log "Detected Ubuntu — installing Docker Engine via apt..."
    apt-get update -y
    apt-get install -y ca-certificates curl gnupg git jq

    install -m 0755 -d /etc/apt/keyrings
    curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
    chmod a+r /etc/apt/keyrings/docker.asc

    echo \
      "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu \
      $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
      | tee /etc/apt/sources.list.d/docker.list > /dev/null

    apt-get update -y
    apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin

    systemctl enable docker
    systemctl start docker
}

install_docker_amazon_linux() {
    log "Detected Amazon Linux — installing Docker via yum/dnf..."
    if command -v dnf &> /dev/null; then
        PKG_MGR="dnf"
    else
        PKG_MGR="yum"
    fi

    $PKG_MGR update -y
    $PKG_MGR install -y docker git jq

    systemctl enable docker
    systemctl start docker

    # Docker Compose v2 plugin (Amazon Linux 2 doesn't ship it via yum)
    mkdir -p /usr/local/lib/docker/cli-plugins
    curl -SL "https://github.com/docker/compose/releases/latest/download/docker-compose-linux-$(uname -m)" \
        -o /usr/local/lib/docker/cli-plugins/docker-compose
    chmod +x /usr/local/lib/docker/cli-plugins/docker-compose
}

main() {
    log "Starting E-Commerce Platform deployment..."

    OS_ID=$(detect_os)
    case "$OS_ID" in
        ubuntu)
            install_docker_ubuntu
            DEFAULT_USER="ubuntu"
            ;;
        amzn)
            install_docker_amazon_linux
            DEFAULT_USER="ec2-user"
            ;;
        *)
            log "Unsupported OS: $OS_ID. This script supports Ubuntu and Amazon Linux 2/2023."
            exit 1
            ;;
    esac

    # Allow the default non-root user to run docker without sudo
    if id "$DEFAULT_USER" &> /dev/null; then
        usermod -aG docker "$DEFAULT_USER"
    fi

    log "Docker version: $(docker --version)"
    log "Docker Compose version: $(docker compose version)"

    # ---- Fetch application source ----
    if [ -d "$APP_DIR" ]; then
        log "Application directory already exists, pulling latest changes..."
        cd "$APP_DIR"
        git pull
    else
        log "Cloning repository from $REPO_URL..."
        git clone "$REPO_URL" "$APP_DIR"
        cd "$APP_DIR"
    fi

    # ---- Write .env file for docker-compose from environment variables ----
    log "Writing .env file..."
    cat > "$APP_DIR/.env" <<EOF
MYSQL_ROOT_PASSWORD=${MYSQL_ROOT_PASSWORD:-$(openssl rand -hex 16)}
DB_USERNAME=${DB_USERNAME:-ecommerce_user}
DB_PASSWORD=${DB_PASSWORD:-$(openssl rand -hex 16)}
JWT_SECRET=${JWT_SECRET:-$(openssl rand -hex 32)}
JWT_EXPIRATION_MS=${JWT_EXPIRATION_MS:-86400000}
JWT_REFRESH_EXPIRATION_MS=${JWT_REFRESH_EXPIRATION_MS:-604800000}
STRIPE_SECRET_KEY=${STRIPE_SECRET_KEY:-sk_test_replace_me}
STRIPE_WEBHOOK_SECRET=${STRIPE_WEBHOOK_SECRET:-whsec_replace_me}
STRIPE_CURRENCY=${STRIPE_CURRENCY:-usd}
EOF
    chmod 600 "$APP_DIR/.env"

    if grep -q "replace_me" "$APP_DIR/.env"; then
        log "WARNING: STRIPE_SECRET_KEY / STRIPE_WEBHOOK_SECRET were not provided."
        log "         Edit $APP_DIR/.env with real Stripe keys before processing payments."
    fi

    # ---- Build and start the stack ----
    log "Building and starting containers (this can take a few minutes on first run)..."
    cd "$APP_DIR"
    docker compose pull --ignore-pull-failures || true
    docker compose up -d --build

    log "Waiting for services to become healthy..."
    sleep 20
    docker compose ps

    log "Deployment complete."
    log "Auth Service:    http://$(curl -s ifconfig.me):8081"
    log "Product Service: http://$(curl -s ifconfig.me):8082"
    log "Order Service:   http://$(curl -s ifconfig.me):8083"
    log "Remember to open ports 8081-8083 (and 22) in your EC2 Security Group."
}

main "$@"
