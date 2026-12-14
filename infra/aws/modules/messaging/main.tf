variable "name" { type = string }
variable "data_key_arn" { type = string }
variable "max_receive_count" {
  type    = number
  default = 5
}

resource "aws_sqs_queue" "webhooks_dlq" {
  name                              = "${var.name}-webhooks-dlq"
  message_retention_seconds         = 1209600 # 14 dias para investigar
  kms_master_key_id                 = var.data_key_arn
  kms_data_key_reuse_period_seconds = 300
}

resource "aws_sqs_queue" "webhooks" {
  name                              = "${var.name}-webhooks"
  visibility_timeout_seconds        = 60
  message_retention_seconds         = 345600
  kms_master_key_id                 = var.data_key_arn
  kms_data_key_reuse_period_seconds = 300
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.webhooks_dlq.arn
    maxReceiveCount     = var.max_receive_count
  })
}

resource "aws_sqs_queue_redrive_allow_policy" "dlq" {
  queue_url = aws_sqs_queue.webhooks_dlq.id
  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.webhooks.arn]
  })
}

# Solo TLS en ambas colas
data "aws_iam_policy_document" "tls" {
  for_each = { webhooks = aws_sqs_queue.webhooks.arn, dlq = aws_sqs_queue.webhooks_dlq.arn }
  statement {
    sid       = "SoloTLS"
    effect    = "Deny"
    actions   = ["sqs:*"]
    resources = [each.value]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_sqs_queue_policy" "webhooks" {
  queue_url = aws_sqs_queue.webhooks.id
  policy    = data.aws_iam_policy_document.tls["webhooks"].json
}

resource "aws_sqs_queue_policy" "dlq" {
  queue_url = aws_sqs_queue.webhooks_dlq.id
  policy    = data.aws_iam_policy_document.tls["dlq"].json
}

output "webhook_queue_arn" { value = aws_sqs_queue.webhooks.arn }
output "webhook_queue_url" { value = aws_sqs_queue.webhooks.id }
output "webhook_queue_name" { value = aws_sqs_queue.webhooks.name }
output "webhook_dlq_arn" { value = aws_sqs_queue.webhooks_dlq.arn }
output "webhook_dlq_name" { value = aws_sqs_queue.webhooks_dlq.name }
