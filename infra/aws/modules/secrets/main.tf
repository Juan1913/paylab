variable "name" { type = string }
variable "data_key_arn" { type = string }
variable "merchants" {
  description = "Comercios de laboratorio (se generan claves falsas con prefijo lab_)."
  type        = list(string)
}
variable "db_host" { type = string }
variable "db_port" { type = number }
variable "db_name" { type = string }
variable "db_username" { type = string }
variable "db_password" {
  type      = string
  sensitive = true
}
variable "recovery_window_days" {
  description = "0 = borrado inmediato (laboratorio: permite recrear el entorno con los mismos nombres)."
  type        = number
}

resource "aws_secretsmanager_secret" "db" {
  name                    = "${var.name}/db/app"
  description             = "Credenciales de la base de datos (laboratorio, datos falsos)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "db" {
  secret_id = aws_secretsmanager_secret.db.id
  secret_string = jsonencode({
    username = var.db_username
    password = var.db_password
    host     = var.db_host
    port     = var.db_port
    dbname   = var.db_name
  })
}

resource "random_id" "merchant_key" {
  for_each    = toset(var.merchants)
  byte_length = 24
}

resource "random_id" "merchant_whsec" {
  for_each    = toset(var.merchants)
  byte_length = 24
}

resource "aws_secretsmanager_secret" "merchant" {
  for_each                = toset(var.merchants)
  name                    = "${var.name}/merchants/${each.key}"
  description             = "Credenciales del comercio ${each.key} (laboratorio, datos falsos)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "merchant" {
  for_each  = toset(var.merchants)
  secret_id = aws_secretsmanager_secret.merchant[each.key].id
  secret_string = jsonencode({
    api_key        = "lab_sk_${random_id.merchant_key[each.key].hex}"
    webhook_secret = "lab_whsec_${random_id.merchant_whsec[each.key].hex}"
  })
}

resource "random_id" "platform" {
  for_each    = toset(["checkout", "admin", "control"])
  byte_length = 24
}

resource "aws_secretsmanager_secret" "platform" {
  name                    = "${var.name}/platform/tokens"
  description             = "Tokens internos de laboratorio (checkout, admin, control)"
  kms_key_id              = var.data_key_arn
  recovery_window_in_days = var.recovery_window_days
}

resource "aws_secretsmanager_secret_version" "platform" {
  secret_id = aws_secretsmanager_secret.platform.id
  secret_string = jsonencode({
    checkout_secret = "lab_${random_id.platform["checkout"].hex}"
    admin_token     = "lab_${random_id.platform["admin"].hex}"
    control_token   = "lab_${random_id.platform["control"].hex}"
  })
}

output "platform_secret_arn" { value = aws_secretsmanager_secret.platform.arn }
output "db_secret_arn" { value = aws_secretsmanager_secret.db.arn }
output "db_secret_name" { value = aws_secretsmanager_secret.db.name }
output "merchant_secret_arns" { value = [for k in sort(var.merchants) : aws_secretsmanager_secret.merchant[k].arn] }
output "merchant_secret_names" { value = [for k in sort(var.merchants) : aws_secretsmanager_secret.merchant[k].name] }
