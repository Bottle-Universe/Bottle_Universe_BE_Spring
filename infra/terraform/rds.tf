resource "aws_db_parameter_group" "postgres16" {
  name        = "${local.name_prefix}-pg16"
  family      = "postgres16"
  description = "PostgreSQL 16 production parameters (TLS enforced, slow query logging)"

  parameter {
    name         = "rds.force_ssl"
    value        = "1"
    apply_method = "pending-reboot"
  }

  parameter {
    name  = "log_min_duration_statement"
    value = "1000"
  }

  tags = {
    Name = "${local.name_prefix}-pg16"
  }
}

resource "aws_db_instance" "postgres" {
  identifier     = "${local.name_prefix}-pg16"
  engine         = "postgres"
  engine_version = "16"
  instance_class = var.rds_instance_class

  allocated_storage     = var.rds_allocated_storage_gb
  max_allocated_storage = var.rds_max_allocated_storage_gb
  storage_type          = "gp3"
  storage_encrypted     = true

  db_name  = var.db_name
  username = var.db_username
  password = var.db_password
  port     = 5432

  db_subnet_group_name   = aws_db_subnet_group.postgres.name
  vpc_security_group_ids = [aws_security_group.rds.id]
  parameter_group_name   = aws_db_parameter_group.postgres16.name
  publicly_accessible    = false
  multi_az               = false

  backup_retention_period      = 7
  backup_window                = "18:00-19:00" # 03:00-04:00 KST
  maintenance_window           = "sun:19:00-sun:20:00"
  auto_minor_version_upgrade   = true
  copy_tags_to_snapshot        = true
  deletion_protection          = var.rds_deletion_protection
  skip_final_snapshot          = !var.rds_deletion_protection
  final_snapshot_identifier    = var.rds_deletion_protection ? "${local.name_prefix}-pg16-final" : null
  performance_insights_enabled = true

  tags = {
    Name = "${local.name_prefix}-pg16"
  }
}
