variable "name" { type = string }
variable "partition" { type = string }
variable "account_id" { type = string }
variable "auditor_trusted_principals" {
  description = "ARNs que pueden asumir el rol auditor. Vacio = cualquier principal de la cuenta con permiso sts:AssumeRole."
  type        = list(string)
}
variable "auditor_external_id" { type = string }
variable "vault_key_arn" { type = string }
variable "data_key_arn" { type = string }
variable "secret_arns" {
  description = "Mapa nombre->ARN de secretos legibles por servicio: db, merchants (lista)."
  type = object({
    db        = string
    platform  = string
    merchants = list(string)
  })
}
variable "webhook_queue_arn" { type = string }
variable "webhook_dlq_arn" { type = string }

locals {
  ecs_trust = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "ecs-tasks.amazonaws.com" }
      Action    = "sts:AssumeRole"
      Condition = { StringEquals = { "aws:SourceAccount" = var.account_id } }
    }]
  })
  services = ["core", "acquirer", "merchantsim", "control"]
}

# Rol de ejecucion de ECS: solo bajar imagen, escribir logs y leer los secretos que se inyectan.
resource "aws_iam_role" "ecs_execution" {
  name               = "${var.name}-ecs-execution"
  assume_role_policy = local.ecs_trust
}

resource "aws_iam_role_policy_attachment" "ecs_execution_managed" {
  role       = aws_iam_role.ecs_execution.name
  policy_arn = "arn:${var.partition}:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

resource "aws_iam_role_policy" "ecs_execution_secrets" {
  name = "inject-secrets"
  role = aws_iam_role.ecs_execution.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Effect = "Allow", Action = ["secretsmanager:GetSecretValue"], Resource = concat([var.secret_arns.db, var.secret_arns.platform], var.secret_arns.merchants) },
      { Effect = "Allow", Action = ["kms:Decrypt"], Resource = [var.data_key_arn] },
    ]
  })
}

# Un rol de tarea por servicio
resource "aws_iam_role" "task" {
  for_each           = toset(local.services)
  name               = "${var.name}-${each.key}-task"
  assume_role_policy = local.ecs_trust
}

# core: usa la llave de la boveda, lee secretos de DB y comercios, produce/consume la cola de webhooks
resource "aws_iam_role_policy" "core" {
  name = "core"
  role = aws_iam_role.task["core"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Sid = "Vault", Effect = "Allow", Action = ["kms:Encrypt", "kms:Decrypt", "kms:GenerateDataKey", "kms:DescribeKey"], Resource = [var.vault_key_arn] },
      { Sid = "DataKey", Effect = "Allow", Action = ["kms:Decrypt", "kms:GenerateDataKey"], Resource = [var.data_key_arn] },
      { Sid = "Secrets", Effect = "Allow", Action = ["secretsmanager:GetSecretValue"], Resource = concat([var.secret_arns.db, var.secret_arns.platform], var.secret_arns.merchants) },
      { Sid = "Webhooks", Effect = "Allow", Action = ["sqs:SendMessage", "sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility", "sqs:GetQueueAttributes", "sqs:GetQueueUrl"], Resource = [var.webhook_queue_arn] },
      { Sid = "DlqSoloEnvio", Effect = "Allow", Action = ["sqs:SendMessage", "sqs:GetQueueAttributes"], Resource = [var.webhook_dlq_arn] },
    ]
  })
}

# merchantsim: solo lee secretos de comercios (sus credenciales de laboratorio)
resource "aws_iam_role_policy" "merchantsim" {
  name = "merchantsim"
  role = aws_iam_role.task["merchantsim"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Effect = "Allow", Action = ["secretsmanager:GetSecretValue"], Resource = var.secret_arns.merchants },
      { Effect = "Allow", Action = ["kms:Decrypt"], Resource = [var.data_key_arn] },
    ]
  })
}

# control: solo lectura de colas (estado); el despliegue lo hace OpenTofu desde fuera de la nube
resource "aws_iam_role_policy" "control" {
  name = "control"
  role = aws_iam_role.task["control"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Effect = "Allow", Action = ["sqs:GetQueueAttributes", "sqs:GetQueueUrl"], Resource = [var.webhook_queue_arn, var.webhook_dlq_arn] },
    ]
  })
}

# acquirer: sin permisos de AWS (rol vacio a proposito; los logs los escribe el rol de ejecucion)

# --- Auditor de SOLO LECTURA (para Prowler y similares) ---
data "aws_iam_policy_document" "auditor_trust" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = length(var.auditor_trusted_principals) > 0 ? var.auditor_trusted_principals : ["arn:${var.partition}:iam::${var.account_id}:root"]
    }
    condition {
      test     = "StringEquals"
      variable = "sts:ExternalId"
      values   = [var.auditor_external_id]
    }
  }
}

resource "aws_iam_role" "auditor" {
  name                 = "${var.name}-auditor"
  description          = "Solo lectura para escaneres de configuracion (SecurityAudit + ViewOnlyAccess)"
  assume_role_policy   = data.aws_iam_policy_document.auditor_trust.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy_attachment" "auditor_security_audit" {
  role       = aws_iam_role.auditor.name
  policy_arn = "arn:${var.partition}:iam::aws:policy/SecurityAudit"
}

resource "aws_iam_role_policy_attachment" "auditor_view_only" {
  role       = aws_iam_role.auditor.name
  policy_arn = "arn:${var.partition}:iam::aws:policy/job-function/ViewOnlyAccess"
}

# Defensa en profundidad: el auditor nunca lee secretos ni descifra, ni escribe.
resource "aws_iam_role_policy" "auditor_deny" {
  name = "deny-secret-material"
  role = aws_iam_role.auditor.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Deny"
      Action = [
        "secretsmanager:GetSecretValue", "ssm:GetParameter*", "kms:Decrypt", "kms:Encrypt",
        "kms:ReEncrypt*", "kms:GenerateDataKey*", "s3:GetObject", "sqs:ReceiveMessage",
      ]
      Resource = "*"
    }]
  })
}

output "ecs_execution_role_arn" { value = aws_iam_role.ecs_execution.arn }
output "task_role_arns" { value = { for k, r in aws_iam_role.task : k => r.arn } }
output "core_task_role_arn" { value = aws_iam_role.task["core"].arn }
output "auditor_role_arn" { value = aws_iam_role.auditor.arn }
output "auditor_role_name" { value = aws_iam_role.auditor.name }
