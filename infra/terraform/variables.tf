variable "aws_region" {
  description = "AWS region (default: Seoul ap-northeast-2)"
  type        = string
  default     = "ap-northeast-2"
}

variable "project_name" {
  description = "Resource naming prefix"
  type        = string
  default     = "bottle-universe"
}

variable "environment" {
  description = "Deployment environment name"
  type        = string
  default     = "prod"
}

variable "vpc_cidr" {
  description = "CIDR block for the dedicated VPC"
  type        = string
  default     = "10.20.0.0/16"
}

variable "ec2_instance_type" {
  description = "ARM64 Graviton EC2 instance type for Spring Core + Python AI + Redis + Caddy"
  type        = string
  default     = "t4g.medium"
}

variable "ec2_root_volume_gb" {
  description = "Encrypted gp3 EBS root volume size in GB"
  type        = number
  default     = 30
}

variable "ssh_allowed_cidr" {
  description = "Optional CIDR for emergency SSH (leave null to rely exclusively on AWS SSM Session Manager)"
  type        = string
  default     = null
}

variable "ssh_key_name" {
  description = "Optional existing EC2 key pair name (not required when using SSM Session Manager)"
  type        = string
  default     = null
}

variable "rds_instance_class" {
  description = "ARM64 Graviton RDS PostgreSQL 16 instance class (db.t4g.micro or db.t4g.small)"
  type        = string
  default     = "db.t4g.micro"
}

variable "rds_allocated_storage_gb" {
  description = "Initial encrypted gp3 storage for RDS PostgreSQL 16 in GB"
  type        = number
  default     = 30
}

variable "rds_max_allocated_storage_gb" {
  description = "Storage autoscaling cap for RDS PostgreSQL 16 in GB"
  type        = number
  default     = 60
}

variable "rds_deletion_protection" {
  description = "Enable RDS deletion protection (set false only before intentional teardown)"
  type        = bool
  default     = true
}

variable "db_name" {
  description = "Initial PostgreSQL database name"
  type        = string
  default     = "bottle_universe"
}

variable "db_username" {
  description = "Master PostgreSQL username"
  type        = string
  default     = "bottle"
}

variable "db_password" {
  description = "Master PostgreSQL password (pass via TF_VAR_db_password or gitignored terraform.tfvars)"
  type        = string
  sensitive   = true

  validation {
    condition     = length(var.db_password) >= 16
    error_message = "db_password must be at least 16 characters."
  }
}

variable "github_repo" {
  description = "GitHub repository in owner/name format allowed to assume the OIDC deploy role on main"
  type        = string
  default     = "Bottle-Universe/Bottle_Universe_BE_Spring"
}

variable "github_oidc_subject" {
  description = "Exact GitHub Actions OIDC subject for main, including immutable repository IDs when applicable"
  type        = string
  default     = null
}

variable "create_github_oidc_provider" {
  description = "Set false if your AWS account already has an OIDC provider for token.actions.githubusercontent.com"
  type        = bool
  default     = true
}

variable "monthly_budget_usd" {
  description = "Monthly AWS Budgets threshold in USD (protects credit burn)"
  type        = number
  default     = 70
}

variable "alert_email" {
  description = "Optional email address for CloudWatch Alarms and AWS Budgets notifications"
  type        = string
  default     = ""
}
