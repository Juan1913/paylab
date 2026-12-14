variable "name" { type = string }
variable "cde_subnet_ids" { type = list(string) }
variable "db_sg_id" { type = string }
variable "data_key_arn" { type = string }
variable "instance_class" { type = string }
variable "engine_version" { type = string }
variable "multi_az" { type = bool }
variable "db_username" { type = string }
variable "db_name" { type = string }
variable "backup_retention_days" { type = number }
variable "deletion_protection" { type = bool }

# Contrasena aleatoria de laboratorio (falsa); vive en el estado y en Secrets Manager.
resource "random_password" "db" {
  length  = 32
  special = false
}

resource "aws_db_subnet_group" "cde" {
  name        = "${var.name}-cde"
  description = "Subredes CDE (sin ruta a internet)"
  subnet_ids  = var.cde_subnet_ids
}

resource "aws_db_parameter_group" "pg" {
  name_prefix = "${var.name}-pg16-"
  family      = "postgres16"
  description = "PostgreSQL endurecido: TLS obligatorio y logging de conexiones"

  parameter {
    name  = "rds.force_ssl"
    value = "1"
  }
  parameter {
    name  = "log_connections"
    value = "1"
  }
  parameter {
    name  = "log_disconnections"
    value = "1"
  }
  parameter {
    name  = "log_statement"
    value = "ddl"
  }
  lifecycle { create_before_destroy = true }
}

resource "aws_db_instance" "this" {
  identifier                          = "${var.name}-db"
  engine                              = "postgres"
  engine_version                      = var.engine_version
  instance_class                      = var.instance_class
  allocated_storage                   = 20
  max_allocated_storage               = 50
  storage_type                        = "gp3"
  storage_encrypted                   = true
  kms_key_id                          = var.data_key_arn
  db_name                             = var.db_name
  username                            = var.db_username
  password                            = random_password.db.result
  port                                = 5432
  db_subnet_group_name                = aws_db_subnet_group.cde.name
  vpc_security_group_ids              = [var.db_sg_id]
  parameter_group_name                = aws_db_parameter_group.pg.name
  publicly_accessible                 = false
  multi_az                            = var.multi_az
  iam_database_authentication_enabled = true
  auto_minor_version_upgrade          = true
  copy_tags_to_snapshot               = true
  backup_retention_period             = var.backup_retention_days
  enabled_cloudwatch_logs_exports     = ["postgresql", "upgrade"]
  # Laboratorio: se debe poder destruir. En entornos reales: deletion_protection=true y snapshot final.
  deletion_protection = var.deletion_protection
  skip_final_snapshot = true
  apply_immediately   = true
}

output "endpoint_address" { value = aws_db_instance.this.address }
output "port" { value = aws_db_instance.this.port }
output "db_name" { value = var.db_name }
output "db_username" { value = var.db_username }
output "db_password" {
  value     = random_password.db.result
  sensitive = true
}
output "identifier" { value = aws_db_instance.this.identifier }
