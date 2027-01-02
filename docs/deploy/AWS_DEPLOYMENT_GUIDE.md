# AWS 프로덕션 배포 및 DB 무중단 승계 가이드 (EC2 Graviton + RDS PG16 + Terraform)

이 문서는 **Bottle Universe Spring Boot Core + Python 3.10 AI + Redis 7 + Caddy(자동 HTTPS) + AWS RDS PostgreSQL 16**을 **AWS 서울 리전(`ap-northeast-2`)**에 **Terraform(IaC)**과 **GitHub Actions OIDC + AWS SSM(Zero-SSH)**으로 배포하는 절차를 정리합니다.

---

## 1. AWS 프로덕션 아키텍처

```mermaid
flowchart LR
    Client["Expo Web / Android Client"] -->|HTTPS 443| DNS["DNS (Route 53 / Cloudflare)"]
    DNS --> EIP["Elastic IP"]

    subgraph VPC["AWS VPC (10.20.0.0/16 · ap-northeast-2)"]
        subgraph Pub["Public Subnet (No Port 22 SSH)"]
            subgraph EC2["EC2 t4g.medium (ARM64 Graviton · 2vCPU/4GB)"]
                Caddy["Caddy 2<br/>Auto TLS · /actuator 403"]
                Spring["Spring Boot 3.4 Core<br/>Java 21 Virtual Threads"]
                PyAI["Python 3.10 AI<br/>Vision · Search · UMAP · Review LLM"]
                Redis[("Redis 7<br/>Rate Limit · L2 Cache")]
                Caddy --> Spring
                Spring --> Redis
                Spring --> PyAI
            end
        end

        subgraph Priv["Private Isolated Subnets (2 AZs · No Public IP)"]
            RDS[("RDS PostgreSQL 16<br/>db.t4g.micro · gp3 Encrypted<br/>TLS Required · SG Isolated")]
        end

        Spring -->|"TCP 5432 (TLS)<br/>EC2 SG only"| RDS
    end

    EC2 -->|"IAM Instance Profile"| S3[("S3 Encrypted Backups<br/>30d Lifecycle")]
    EC2 -.->|"Metrics & Alarms"| CW["CloudWatch + SNS + Budgets"]
    GHA["GitHub Actions<br/>(ARM64 Build + OIDC)"] -->|"Push"| ECR["Private Amazon ECR"]
    EC2 -->|"Pull"| ECR
    GHA -->|"OIDC AssumeRole<br/>ssm:SendCommand"| EC2
    PyAI --> BizRouter["BizRouter AI Gateway"]
```

### 설계 핵심 포인트
- **네트워크 격리**: RDS PostgreSQL 16은 퍼블릭 IP가 없는 Private Subnet에 배치하고, Security Group에서 **EC2 SG의 5432 포트만 허용**합니다.
- **Zero-SSH 운영**: EC2에 22번 포트를 열지 않고 **AWS SSM Session Manager**로 접속하며, CD 파이프라인도 **GitHub OIDC + SSM**으로 동작해 정적 AWS 키나 SSH 개인키가 필요 없습니다.
- **비용 최적화 (월 약 7~9만원 / AWS 크레딧 100만원으로 1년 이상 운영)**:
  - ARM64 Graviton(`t4g.medium` + `db.t4g.micro`) 채택, NAT Gateway($35/월) 및 ALB($20/월) 제거(Caddy 자동 HTTPS 대체), AWS Budgets 월 상한 알람 기본 포함.

---

## 2. 사전 준비 (로컬 머신)

```bash
# 1. AWS CLI 자격 증명 설정 (IAM User 또는 aws sso login)
aws configure
aws sts get-caller-identity

# 2. Terraform 설치 (macOS Homebrew 기준)
brew tap hashicorp/tap && brew install hashicorp/tap/terraform
# Session Manager 플러그인 (Zero-SSH 접속용)
brew install --cask session-manager-plugin
```

---

## 3. Terraform으로 AWS 인프라 생성 (`infra/terraform/`)

```bash
cd infra/terraform
cp terraform.tfvars.example terraform.tfvars
# terraform.tfvars에서 alert_email 등을 수정 (db_password는 환경변수 권장)

export TF_VAR_db_password="$(openssl rand -hex 20)"
echo "RDS DB_PASSWORD=${TF_VAR_db_password}"   # 안전한 비밀번호 관리자에 저장

terraform init
terraform plan
terraform apply
```

`terraform apply`가 끝나면 배포에 필요한 출력값을 확인합니다.
- `ec2_public_ip`: 도메인 `A` 레코드 연결 IP
- `ec2_instance_id`: GitHub Secret `AWS_EC2_INSTANCE_ID`
- `rds_endpoint`: `.env.prod`의 `DB_HOST`
- `s3_backup_bucket`: DB 덤프 이관 및 일일 백업용 S3 버킷
- `product_images_base_url`: 상품 사진 주소 접두어 (`products.image_url`에 저장, 6.3절)
- `github_deploy_role_arn`: GitHub Secret `AWS_DEPLOY_ROLE_ARN`
- `ecr_repository_prefix`: GitHub Actions 변수 `AWS_ECR_REPOSITORY_PREFIX`
- `ssm_connect_command`: EC2 Zero-SSH 접속 명령어

> **DNS 설정**: 도메인 DNS에 `A` 레코드 `api.your-domain.com → <ec2_public_ip>`를 등록합니다.

---

## 4. 기존 FastAPI 운영 DB(16.8만 건) 무중단 승계

Private Subnet의 RDS에 직접 접근하지 않고 **S3 암호화 버킷 → EC2(SSM) → RDS** 경로로 안전하게 복원합니다.

### 4.1 기존 FastAPI 서버에서 덤프 생성 후 S3 업로드
```bash
pg_dump --format=custom --no-owner --no-privileges \
  "$OLD_DATABASE_URL" -f bottle_universe_as_is.dump

aws s3 cp bottle_universe_as_is.dump \
  "s3://<s3_backup_bucket>/migration/bottle_universe_as_is.dump" --sse AES256
```

### 4.2 EC2에 SSM 접속 후 `.env.prod` 작성 및 RDS 복원
```bash
# 로컬에서 Zero-SSH 접속 (terraform output ssm_connect_command)
aws ssm start-session --region ap-northeast-2 --target <ec2_instance_id>

# EC2 내부 (ubuntu 사용자로 전환)
sudo su - ubuntu
cd /opt/bottle-universe

# 운영 환경변수 작성
cp deploy/env.prod.example .env.prod
chmod 600 .env.prod
vi .env.prod   # API_DOMAIN, DB_HOST(rds_endpoint), DB_PASSWORD, 기존 JWT_SECRET, SMTP/SES, OAuth, BizRouter 입력

# S3에서 덤프 다운로드 및 RDS 복원
source .env.prod && source .aws-infra.env
aws s3 cp "s3://${S3_BACKUP_BUCKET}/migration/bottle_universe_as_is.dump" ./backups/

PGPASSWORD="${DB_PASSWORD}" PGSSLMODE=require psql \
  -h "${DB_HOST}" -p "${DB_PORT}" -U "${DB_USERNAME}" -d "${DB_NAME}" \
  -c "CREATE EXTENSION IF NOT EXISTS vector; CREATE EXTENSION IF NOT EXISTS pg_trgm;"

PGPASSWORD="${DB_PASSWORD}" PGSSLMODE=require pg_restore \
  --no-owner --no-privileges --clean --if-exists \
  -h "${DB_HOST}" -p "${DB_PORT}" -U "${DB_USERNAME}" -d "${DB_NAME}" \
  ./backups/bottle_universe_as_is.dump

# 복원 건수 확인 (상품 약 168,363건 · 향미 평가 4,665건 · 외부 리뷰 4,701건)
# 향미 평가가 0건이면 /health는 정상이어도 향미 평균과 추천이 비어 있다.
PGPASSWORD="${DB_PASSWORD}" PGSSLMODE=require psql \
  -h "${DB_HOST}" -p "${DB_PORT}" -U "${DB_USERNAME}" -d "${DB_NAME}" \
  -c "SELECT (SELECT COUNT(*) FROM products WHERE is_active) AS active_products,
             (SELECT COUNT(*) FROM flavor_observations) AS flavor_observations,
             (SELECT COUNT(*) FROM external_reviews) AS external_reviews;"
```

---

## 5. 애플리케이션 기동 (Flyway `V1→V14` 자동 승계) 및 3D 향미 좌표 백필

```bash
cd /opt/bottle-universe

# 1. 전체 스택 기동 (초기 로컬 이미지 빌드)
docker compose --env-file .env.prod -f docker-compose.prod.yml up -d --build

# 2. Flyway V1 베이스라인 마킹 및 V2~V14 적용 로그 확인
docker compose --env-file .env.prod -f docker-compose.prod.yml logs -f spring-core

# 3. 카탈로그에서 빠진 상품 넣기 (먼저 --dry-run으로 넣을 상품 확인)
#    products.csv 열은 처음 카탈로그를 만든 통합 데이터셋과 같다. 이미 있는 상품은 바뀌지 않는다.
source .env.prod
docker compose --env-file .env.prod -f docker-compose.prod.yml run --rm \
  -e "DATABASE_URL=postgresql://${DB_USERNAME}:${DB_PASSWORD}@${DB_HOST}:${DB_PORT}/${DB_NAME}?sslmode=require" \
  -v "$PWD/products.csv:/tmp/products.csv:ro" \
  python-ai python -m scripts.add_missing_products /tmp/products.csv

# 4. 출처만 다른 같은 위스키 묶기 (V9 product_groups, 먼저 --dry-run으로 묶음 확인)
#    상품이나 향미 평가를 추가했으면 다시 실행하고, 이어서 5번 좌표 백필도 다시 돌린다.
source .env.prod
docker compose --env-file .env.prod -f docker-compose.prod.yml run --rm \
  -e "DATABASE_URL=postgresql://${DB_USERNAME}:${DB_PASSWORD}@${DB_HOST}:${DB_PORT}/${DB_NAME}?sslmode=require" \
  python-ai python -m scripts.link_duplicate_products

# 5. 앱 별자리용 3D 향미 좌표 백필 (RDS TLS 연결, 먼저 --dry-run으로 건수 확인)
#    예전 백필의 models/flavor_embedder.pkl이 있으면 지우고 python-ai를 재시작한다.
source .env.prod
docker compose --env-file .env.prod -f docker-compose.prod.yml run --rm \
  -e "DATABASE_URL=postgresql://${DB_USERNAME}:${DB_PASSWORD}@${DB_HOST}:${DB_PORT}/${DB_NAME}?sslmode=require" \
  python-ai python -m scripts.backfill_product_flavors \
  --version anchored-v2

# 6. 상품의 한글·영문 이름 넣기 (V10, --dry-run으로 바뀔 건수와 건너뛴 상품을 확인한 뒤 빼고 다시 실행)
#    names.csv 열은 product_id,name,name_ko,name_en,aliases다. 원어 이름(name)은 확인용이라 DB에서 바뀌지 않는다.
#    --dry-run도 실제로 고친 뒤 취소한다. 서비스 중인 DB에 1만 건 넘게 넣을 때는 파일을 나누고 한가한 시간에 넣는다.
source .env.prod
docker compose --env-file .env.prod -f docker-compose.prod.yml run --rm \
  -e "DATABASE_URL=postgresql://${DB_USERNAME}:${DB_PASSWORD}@${DB_HOST}:${DB_PORT}/${DB_NAME}?sslmode=require" \
  -v "$PWD/names.csv:/tmp/names.csv:ro" \
  python-ai python -m scripts.import_product_names /tmp/names.csv --dry-run

# 7. 외부 HTTPS 스모크 체크 (Caddy 자동 Let's Encrypt 인증서 발급)
curl -fsS "https://${API_DOMAIN}/health" | jq .
curl -fsS "https://${API_DOMAIN}/v1/dogam/countries" | jq '.country_count, .product_total'
```

---

## 6. GitHub Actions OIDC 자동 배포 및 일일 S3 백업 설정

### 6.1 GitHub Actions 배포 설정 (`Settings → Secrets and variables → Actions`)

- GitHub Secret `AWS_DEPLOY_ROLE_ARN`에는 Terraform 출력 `github_deploy_role_arn`을 등록합니다.
- GitHub Secret `AWS_EC2_INSTANCE_ID`에는 Terraform 출력 `ec2_instance_id`를 등록합니다.
- GitHub Actions 변수 `AWS_ECR_REPOSITORY_PREFIX`에는 Terraform 출력 `ecr_repository_prefix`를 등록합니다.
- GitHub Actions 변수 `AWS_REGION`에는 AWS 리전을 등록합니다. 기본값은 `ap-northeast-2`입니다.
- GitHub Actions 변수 `AWS_DEPLOY_HEALTH_URL`에는 EC2의 공개 HTTPS `/health` 주소를 등록합니다.

`main`에 코드가 머지되면 GitHub Actions가 OIDC로 AWS에 인증하고 ARM64 이미지 두 개를 커밋 SHA 태그로 비공개 ECR에 올립니다. EC2는 인스턴스 역할로 이미지를 내려받고, 워크플로는 SSM 배포와 공개 HTTPS `/health`를 확인합니다. 빈 카탈로그에서는 `catalog_empty`가 표시될 수 있습니다. 서버가 막 떠서 상품을 아직 다 세지 못했으면 `catalog_counting`입니다. 배포 스크립트는 이 값이거나 요청이 실패하면 다시 묻고, 60초가 지나도 DB가 확인되지 않으면 이전 버전으로 되돌립니다. `/health`의 상품 수와 DB 상태는 1~2분(길어도 5분) 늦을 수 있습니다.

이전 서버를 내리고 새 서버를 켜는 방식이라 배포하는 동안 API가 1분쯤 멈춥니다. 마이그레이션은 상품을 쓰는 작업이 끝나기를 기다리다 실패할 수 있으므로, 이름 넣기 같은 대량 쓰기나 매일 12:30(KST) 백업과 겹치지 않게 배포합니다.

EC2에서 배포된 이미지 설정을 재사용하려면 Compose에 `--env-file .env.prod --env-file /etc/bottle-universe/release.env`를 지정합니다. 고정 IP에서 HTTPS를 제공하는 호스트에서는 `-f docker-compose.prod.yml -f /etc/bottle-universe/compose.ip.yml`도 함께 지정합니다.

### 6.2 EC2 일일 RDS 논리 백업 → S3 자동 업로드 (crontab)
```bash
chmod +x /opt/bottle-universe/deploy/backup-rds-to-s3.sh
crontab -e
# 매일 03:30 UTC (12:30 KST) S3 암호화 백업 (30일 후 S3 Lifecycle 자동 만료)
30 3 * * * /opt/bottle-universe/deploy/backup-rds-to-s3.sh >> /opt/bottle-universe/backups/cron.log 2>&1
```

### 6.3 상품 사진 저장소 (`infra/terraform/product_images.tf`)

앱은 `products.image_url`을 그대로 불러옵니다. 그래서 이 버킷의 `products/` 아래 파일은 주소를 알면 로그인 없이 열립니다. 파일 목록은 공개하지 않습니다.

파일 이름은 `<상품ID>-<내용 해시 12자리>.webp`로 짓습니다. 사진을 바꾸면 주소도 바뀝니다. 캐시는 사진을 내렸을 때 남은 사본이 오래가지 않도록 하루로 둡니다. 원본은 긴 변 800px WebP로 줄여서 올립니다.

```bash
aws s3 cp ./webp/ "s3://<상품 사진 버킷>/products/" --recursive \
  --content-type image/webp --cache-control "public, max-age=86400"
```

올린 뒤 `products.image_url`을 `<product_images_base_url>/<파일 이름>`으로 바꿉니다. 추천 응답에도 바로 반영됩니다. 사진이 생긴 상품이 추천에서 조금 앞에 오는 것만 5분쯤 뒤에 반영됩니다.

> **공개 전 확인**: `image_source = 's3:internal-test'`인 사진은 사용 허락을 확인하지 않은 내부 테스트용입니다. 앱을 외부에 공개하기 전에 교체하거나 내려야 합니다.

DB 주소만 바꾸면 예전 파일은 계속 열립니다. 사진을 내릴 때는 아래 순서로 S3 파일까지 지웁니다.

1. `products.image_url`과 `image_source`를 새 값이나 `NULL`로 바꿉니다.
2. 버킷의 파일 목록과 `products.image_url`을 대조해, DB에서 쓰지 않는 파일을 S3에서 모두 지웁니다.
3. 지운 파일의 주소를 로그인 없이 열어 `403`이 나오는지 확인합니다. 이미 받아 간 기기나 브라우저에는 최대 하루 동안 사본이 남을 수 있습니다.

### 6.4 로그인 복귀 주소 (`deploy/auth-site/`)

앱은 카카오·구글 로그인 결과를 `https://auth.bottleuniverse.app/oauth/{google,kakao}/callback`으로 받습니다. 설정은 `deploy/Caddyfile`에, 내려 주는 파일은 `deploy/auth-site/`에 있고 배포할 때 함께 반영됩니다.

| 파일 | 용도 |
|---|---|
| `.well-known/assetlinks.json` | Android가 이 도메인의 링크를 앱으로 열어도 되는지 확인합니다. 앱 서명 키가 늘거나 바뀌면 지문을 고칩니다. |
| `.well-known/apple-app-site-association` | iOS에서 같은 역할을 합니다. |
| `oauth-callback/callback.html` | Android가 로그인 결과를 앱 대신 브라우저로 열었을 때 앱을 다시 엽니다. 이 페이지가 없으면 404가 나오고 로그인을 마칠 수 없습니다. |

새 서버로 옮길 때는 `auth` DNS 레코드도 새 서버를 가리키게 바꿉니다. 로그인 코드가 주소에 들어 있으므로 두 callback 주소는 리다이렉트하거나 접속 로그에 남기지 않습니다.

---

## 7. 리소스 정리 (크레딧 종료 시)

```bash
cd infra/terraform
# 상품 사진 버킷은 비어 있어야 지워지므로 파일을 먼저 삭제
aws s3 rm "s3://<상품 사진 버킷>/products/" --recursive
# RDS 삭제 보호 해제 후 전체 정리
terraform apply -var="rds_deletion_protection=false"
terraform destroy -var="rds_deletion_protection=false"
```
