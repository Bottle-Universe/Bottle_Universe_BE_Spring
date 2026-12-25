output "ec2_public_ip" {
  description = "Static Elastic IP to point your API domain A record to"
  value       = aws_eip.app.public_ip
}

output "ec2_instance_id" {
  description = "EC2 instance ID (register as GitHub Secret AWS_EC2_INSTANCE_ID)"
  value       = aws_instance.app.id
}

output "rds_endpoint" {
  description = "Private RDS PostgreSQL 16 endpoint hostname (use as DB_HOST in .env.prod)"
  value       = aws_db_instance.postgres.address
}

output "rds_port" {
  description = "RDS PostgreSQL port"
  value       = aws_db_instance.postgres.port
}

output "s3_backup_bucket" {
  description = "Private S3 bucket for DB migration dumps and automated backups"
  value       = aws_s3_bucket.backups.bucket
}

output "github_deploy_role_arn" {
  description = "IAM Role ARN for GitHub Actions OIDC (register as GitHub Secret AWS_DEPLOY_ROLE_ARN)"
  value       = aws_iam_role.github_deploy.arn
}

output "ecr_repository_prefix" {
  description = "GitHub Actions variable AWS_ECR_REPOSITORY_PREFIX"
  value       = local.name_prefix
}

output "ssm_connect_command" {
  description = "Zero-SSH shell command to connect to the EC2 host via AWS SSM Session Manager"
  value       = "aws ssm start-session --region ${var.aws_region} --target ${aws_instance.app.id}"
}

output "product_images_base_url" {
  description = "Base URL for product photos stored in products.image_url"
  value       = "https://${aws_s3_bucket.product_images.bucket_regional_domain_name}/products"
}
