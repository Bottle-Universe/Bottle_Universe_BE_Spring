# Oracle Cloud (OCI) Always Free 배포 및 DB 무중단 이관 가이드

이 문서는 **Bottle Universe Spring Boot Core + Python 3.10 AI + PostgreSQL 16 + Redis 7 + Caddy(자동 HTTPS)** 전체 스택을 **Oracle Cloud (OCI) Always Free ARM64** 서버에 배포하고, 기존 FastAPI 운영 DB(16.8만 건)를 무손실로 승계하는 절차를 정리합니다.

---

## 1. OCI Always Free VM 준비 (영구 0원 한도)

1. **계정 생성 및 리전 선택**
   - 홈 리전: **춘천(`ap-chuncheon-1`)** 또는 **서울(`ap-seoul-1`)** 선택 *(가입 후 변경 불가)*
   - ARM 재고 부족(`Out of host capacity`)이 발생하면 **Pay-As-You-Go(종량제)** 로 업그레이드한 뒤 아래 Always Free 한도 이내로 생성합니다.
   - **과금 방지 안전장치**: OCI 콘솔 `Billing & Cost Management → Budgets`에서 월 **$1 예산 알림**을 먼저 설정하세요.
2. **인스턴스 생성 (`Compute → Instances → Create instance`)**
   - **Image**: `Ubuntu 24.04 Minimal aarch64`
   - **Shape**: `Ampere` → **`VM.Standard.A1.Flex`** — **2~4 OCPU / 12~24GB RAM** *(Always Free 총 한도: 4 OCPU / 24GB RAM)*
   - **Networking**: Public IPv4 할당 활성화
   - **Boot Volume**: **100GB** 지정 *(Always Free 블록 볼륨 총 한도: 200GB)*
   - **SSH Key**: 공개키 등록 또는 생성된 `.key` 파일 안전 보관
3. **DNS 연결**
   - 보유한 도메인 DNS에서 `A` 레코드 추가: `api.your-domain.com → <OCI Public IP>`
   - *(Cloudflare 사용 시 첫 인증서 발급 확인까지 `DNS only(회색 구름)`로 두고, HTTPS 확인 후 `Proxied`로 전환 가능)*

---

## 2. 방화벽 2중 오픈 (OCI 필수)

OCI는 웹 콘솔과 VM 내부 `iptables` 두 곳을 모두 열어야 `80`/`443` 트래픽이 들어옵니다.

### 2.1 OCI 웹 콘솔 Security List
- `Networking → Virtual Cloud Networks → <VCN> → Public Subnet → Default Security List → Add Ingress Rules`:
  - Source CIDR `0.0.0.0/0`, IP Protocol `TCP`, Destination Port `80`
  - Source CIDR `0.0.0.0/0`, IP Protocol `TCP`, Destination Port `443`
  - *(선택)* HTTP/3용 UDP `443`

### 2.2 Ubuntu VM 내부 `iptables` 및 Docker 설치
```bash
ssh -i <your-key.pem> ubuntu@<OCI_PUBLIC_IP>

# 1. 시스템 업데이트 및 80/443 포트 영구 허용
sudo apt-get update && sudo apt-get install -y git curl ca-certificates iptables-persistent
sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 80 -j ACCEPT
sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 443 -j ACCEPT
sudo iptables -I INPUT 6 -m state --state NEW -p udp --dport 443 -j ACCEPT
sudo netfilter-persistent save

# 2. Docker Engine + Compose 플러그인 설치
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker "$USER"
newgrp docker
docker --version && docker compose version
```

---

## 3. 소스 체크아웃 및 운영 환경변수 설정

```bash
sudo mkdir -p /opt/bottle-universe
sudo chown "$USER:$USER" /opt/bottle-universe
cd /opt/bottle-universe

git clone https://github.com/Bottle-Universe/Bottle_Universe_BE_Spring.git .
mkdir -p models backups

# 운영 환경변수 파일 생성
cp deploy/env.prod.example .env.prod
chmod 600 .env.prod

# 강력한 랜덤 시크릿 생성 참고
openssl rand -hex 32
```

`.env.prod`에서 반드시 아래 항목을 실제 값으로 채우세요:
- `API_DOMAIN`: 연결한 API 도메인 (예: `api.bottleuniverse.app`)
- `DB_PASSWORD`, `REDIS_PASSWORD`, `PYTHON_AI_INTERNAL_TOKEN`
- **`JWT_SECRET`**: 기존 FastAPI 회원의 무중단 토큰 유지를 위해 **기존 FastAPI 서버의 `JWT_SECRET`과 동일한 값**(최소 32 UTF-8 바이트) 입력
- `CORS_ALLOWED_ORIGINS`: 프론트엔드 운영 도메인 (`https://...`)
- `EMAIL_FROM`, `EMAIL_VERIFICATION_URL`, `SMTP_HOST`, `SMTP_USERNAME`, `SMTP_PASSWORD`
- `GOOGLE_*`, `KAKAO_*`, `BIZROUTER_API_KEY`

---

## 4. 기존 FastAPI 운영 DB(16.8만 건) 무중단 승계

### 4.1 기존 FastAPI 서버에서 DB 덤프 추출
```bash
# 기존 FastAPI 서버에서 실행 (pg_dump custom format 권장)
pg_dump --format=custom --no-owner --no-privileges \
  "$OLD_DATABASE_URL" -f bottle_universe_as_is.dump

# OCI VM으로 전송
scp -i <your-key.pem> bottle_universe_as_is.dump ubuntu@<OCI_PUBLIC_IP>:/opt/bottle-universe/backups/
```

### 4.2 OCI PostgreSQL 16만 먼저 기동 후 덤프 복원
```bash
cd /opt/bottle-universe

# 1. PostgreSQL + Redis만 먼저 기동
docker compose --env-file .env.prod -f docker-compose.prod.yml up -d postgres redis

# 2. PostgreSQL 준비 대기 후 덤프 복원 (pgvector 확장 선설치)
docker compose --env-file .env.prod -f docker-compose.prod.yml exec -T postgres \
  psql -U bottle -d bottle_universe -c "CREATE EXTENSION IF NOT EXISTS vector; CREATE EXTENSION IF NOT EXISTS pg_trgm;"

docker compose --env-file .env.prod -f docker-compose.prod.yml exec -T postgres \
  pg_restore --no-owner --no-privileges --clean --if-exists \
  -U bottle -d bottle_universe /backups/bottle_universe_as_is.dump

# 3. 복원 건수 확인 (약 168,363건)
docker compose --env-file .env.prod -f docker-compose.prod.yml exec -T postgres \
  psql -U bottle -d bottle_universe -c "SELECT COUNT(*) AS active_products FROM products WHERE is_active = true;"
```

### 4.3 전체 스택 기동 (Flyway `V1` 베이스라인 마킹 → `V2`·`V3`·`V4` 자동 실행)
`.env.prod`에 `FLYWAY_BASELINE_ON_MIGRATE=true`가 설정되어 있으므로, 기존 `alembic_version=0007` DB에 `V1`이 자동 베이스라인 마킹된 뒤 `V2`(Refresh Family), `V3`(도감 `country_iso` 백필·인덱스), `V4`(3D 좌표 테이블)가 순서대로 안전하게 적용됩니다.

```bash
# 로컬 직접 빌드 실행 (초기 1회 또는 GHCR 이미지 Pull 사용 시 --build 생략)
docker compose --env-file .env.prod -f docker-compose.prod.yml up -d --build

# 마이그레이션 및 기동 로그 확인
docker compose --env-file .env.prod -f docker-compose.prod.yml logs -f spring-core
```

---

## 5. 3D 향미 좌표 모델 백필 및 스모크 검증

```bash
# 1. 3D UMAP 모델 학습 + flavor_models/product_flavors 적재 (임시 파일 -> 원자적 교체 -> 커밋)
docker compose --env-file .env.prod -f docker-compose.prod.yml run --rm \
  -v "$(pwd)/models:/models" \
  -e "DATABASE_URL=postgresql://bottle:$(grep '^DB_PASSWORD=' .env.prod | cut -d= -f2-)@postgres:5432/bottle_universe" \
  python-ai python -m scripts.backfill_product_flavors \
  --version umap-v1 --model-out /models/flavor_embedder.pkl

# 2. python-ai 재시작으로 신규 모델 마운트 반영
docker compose --env-file .env.prod -f docker-compose.prod.yml restart python-ai

# 3. 외부 HTTPS 스모크 체크 (Caddy 자동 Let's Encrypt 발급 확인)
curl -fsS https://<API_DOMAIN>/health | jq .
curl -fsS https://<API_DOMAIN>/v1/dogam/countries | jq '.country_count, .product_total'
```

---

## 6. GitHub Actions 자동 배포(CD) 및 일일 DB 백업 (선택)

### 6.1 GitHub Actions ARM64 자동 배포 연결
`.github/workflows/deploy.yml`은 `main` 푸시 시 무료 ARM64 러너(`ubuntu-24.04-arm`)로 `spring-core`, `python-ai` 이미지를 GHCR에 빌드·푸시합니다.
1. GitHub Packages에서 두 이미지(`bottle_universe_be_spring-core`, `bottle_universe_be_spring-ai`)의 Visibility를 **Public**으로 설정합니다.
2. Repository `Settings → Secrets and variables → Actions`에 아래 3개 Secrets를 등록하면 `main` 푸시마다 OCI 서버에 자동 배포됩니다:
   - `OCI_HOST`: OCI Public IP
   - `OCI_USER`: `ubuntu`
   - `OCI_SSH_KEY`: 배포용 SSH 개인키 전문
   - *(선택)* `OCI_APP_DIR`: 기본값 `/opt/bottle-universe`

### 6.2 매일 새벽 자동 PostgreSQL 백업 (crontab)
```bash
crontab -e
# 매일 새벽 03:30 UTC 백업 + 14일 초과 백업 자동 정리
30 3 * * * cd /opt/bottle-universe && docker compose --env-file .env.prod -f docker-compose.prod.yml exec -T postgres pg_dump --format=custom -U bottle -d bottle_universe > /opt/bottle-universe/backups/db-$(date +\%F).dump && find /opt/bottle-universe/backups -name 'db-*.dump' -mtime +14 -delete
```
