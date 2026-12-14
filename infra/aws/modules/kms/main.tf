variable "name" { type = string }
variable "region" { type = string }
variable "account_id" { type = string }
variable "partition" { type = string }
variable "vault_user_role_arns" {
  description = "Unicos roles autorizados a usar la llave de la boveda (cifrar/descifrar PAN)."
  type        = list(string)
}
variable "data_user_role_arns" {
  description = "Roles que usan la llave de datos (secretos, SQS, logs)."
  type        = list(string)
}
variable "auditor_role_arn" { type = string }
variable "cloudtrail_name" { type = string }
variable "deletion_window_days" {
  type    = number
  default = 30
}

locals {
  root = "arn:${var.partition}:iam::${var.account_id}:root"
  admin_actions = [
    "kms:Create*", "kms:Describe*", "kms:Enable*", "kms:List*", "kms:Put*", "kms:Update*",
    "kms:Revoke*", "kms:Disable*", "kms:Get*", "kms:Delete*", "kms:TagResource", "kms:UntagResource",
    "kms:ScheduleKeyDeletion", "kms:CancelKeyDeletion",
  ]
  crypto_actions = ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*"]
}

# Llave de la boveda de tokens: gestion separada del uso; solo el rol de la boveda cifra/descifra.
data "aws_iam_policy_document" "vault" {
  statement {
    sid       = "AdminSinUso"
    actions   = local.admin_actions
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [local.root]
    }
  }
  statement {
    sid       = "UsoSoloBoveda"
    actions   = concat(local.crypto_actions, ["kms:DescribeKey"])
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = var.vault_user_role_arns
    }
  }
  statement {
    sid       = "AuditorLectura"
    actions   = ["kms:DescribeKey", "kms:GetKeyRotationStatus", "kms:GetKeyPolicy", "kms:ListResourceTags"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [var.auditor_role_arn]
    }
  }
  statement {
    sid       = "DenegarCriptoAOtros"
    effect    = "Deny"
    actions   = local.crypto_actions
    resources = ["*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "StringNotEquals"
      variable = "aws:PrincipalArn"
      values   = var.vault_user_role_arns
    }
  }
}

resource "aws_kms_key" "vault" {
  description              = "${var.name} boveda de tokens (PAN cifrado)"
  enable_key_rotation      = true
  rotation_period_in_days  = 365
  deletion_window_in_days  = var.deletion_window_days
  customer_master_key_spec = "SYMMETRIC_DEFAULT"
  key_usage                = "ENCRYPT_DECRYPT"
  multi_region             = false
  policy                   = data.aws_iam_policy_document.vault.json
  tags                     = { Name = "${var.name}-vault", purpose = "token-vault" }
}

resource "aws_kms_alias" "vault" {
  name          = "alias/${var.name}-vault"
  target_key_id = aws_kms_key.vault.key_id
}

# Llave de datos (secretos, RDS, SQS, logs). La cuenta delega en IAM (patron estandar de AWS)
# y los servicios de logging entran por principal de servicio con condicion de origen.
data "aws_iam_policy_document" "data" {
  statement {
    sid       = "DelegarEnIAM"
    actions   = ["kms:*"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [local.root]
    }
  }
  statement {
    sid       = "CloudWatchLogs"
    actions   = ["kms:Encrypt*", "kms:Decrypt*", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:Describe*"]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["logs.${var.region}.amazonaws.com"]
    }
    condition {
      test     = "ArnLike"
      variable = "kms:EncryptionContext:aws:logs:arn"
      values   = ["arn:${var.partition}:logs:${var.region}:${var.account_id}:log-group:*"]
    }
  }
  statement {
    sid       = "CloudTrail"
    actions   = ["kms:GenerateDataKey*", "kms:DescribeKey"]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["cloudtrail.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceArn"
      values   = ["arn:${var.partition}:cloudtrail:${var.region}:${var.account_id}:trail/${var.cloudtrail_name}"]
    }
  }
  statement {
    sid       = "FlowLogsEntrega"
    actions   = ["kms:GenerateDataKey*", "kms:Decrypt", "kms:DescribeKey"]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["delivery.logs.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [var.account_id]
    }
  }
  statement {
    sid       = "UsoRolesDeServicio"
    actions   = concat(local.crypto_actions, ["kms:DescribeKey"])
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = var.data_user_role_arns
    }
  }
  statement {
    sid       = "AuditorLectura"
    actions   = ["kms:DescribeKey", "kms:GetKeyRotationStatus", "kms:GetKeyPolicy", "kms:ListResourceTags"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [var.auditor_role_arn]
    }
  }
}

resource "aws_kms_key" "data" {
  description             = "${var.name} datos (secretos, RDS, SQS, logs)"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  deletion_window_in_days = var.deletion_window_days
  policy                  = data.aws_iam_policy_document.data.json
  tags                    = { Name = "${var.name}-data", purpose = "data-at-rest" }
}

resource "aws_kms_alias" "data" {
  name          = "alias/${var.name}-data"
  target_key_id = aws_kms_key.data.key_id
}

output "vault_key_arn" { value = aws_kms_key.vault.arn }
output "vault_key_id" { value = aws_kms_key.vault.key_id }
output "vault_key_alias" { value = aws_kms_alias.vault.name }
output "data_key_arn" { value = aws_kms_key.data.arn }
output "data_key_id" { value = aws_kms_key.data.key_id }
