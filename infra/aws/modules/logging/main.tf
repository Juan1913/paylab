variable "name" { type = string }
variable "region" { type = string }
variable "account_id" { type = string }
variable "partition" { type = string }
variable "data_key_arn" { type = string }
variable "retention_days" { type = number }
variable "enable_cloudtrail" { type = bool }
variable "cloudtrail_name" { type = string }

data "aws_elb_service_account" "this" {}

locals {
  trail_arn = "arn:${var.partition}:cloudtrail:${var.region}:${var.account_id}:trail/${var.cloudtrail_name}"
}

# Bucket central de logs: CloudTrail + flow logs (SSE-KMS)
module "logs" {
  source         = "../log_bucket"
  bucket_name    = "${var.name}-logs-${var.account_id}"
  kms_key_arn    = var.data_key_arn
  retention_days = var.retention_days
  extra_policy_statements = [
    {
      sid            = "CloudTrailAcl"
      actions        = ["s3:GetBucketAcl"]
      resources      = ["BUCKET_ARN"]
      principal_type = "Service"
      principals     = ["cloudtrail.amazonaws.com"]
      conditions     = [{ test = "StringEquals", variable = "aws:SourceArn", values = [local.trail_arn] }]
    },
    {
      sid            = "CloudTrailWrite"
      actions        = ["s3:PutObject"]
      resources      = ["BUCKET_ARN/cloudtrail/AWSLogs/${var.account_id}/*"]
      principal_type = "Service"
      principals     = ["cloudtrail.amazonaws.com"]
      conditions = [
        { test = "StringEquals", variable = "s3:x-amz-acl", values = ["bucket-owner-full-control"] },
        { test = "StringEquals", variable = "aws:SourceArn", values = [local.trail_arn] },
      ]
    },
    {
      sid            = "FlowLogsAcl"
      actions        = ["s3:GetBucketAcl", "s3:ListBucket"]
      resources      = ["BUCKET_ARN"]
      principal_type = "Service"
      principals     = ["delivery.logs.amazonaws.com"]
      conditions     = [{ test = "StringEquals", variable = "aws:SourceAccount", values = [var.account_id] }]
    },
    {
      sid            = "FlowLogsWrite"
      actions        = ["s3:PutObject"]
      resources      = ["BUCKET_ARN/vpc-flow/AWSLogs/${var.account_id}/*"]
      principal_type = "Service"
      principals     = ["delivery.logs.amazonaws.com"]
      conditions = [
        { test = "StringEquals", variable = "s3:x-amz-acl", values = ["bucket-owner-full-control"] },
        { test = "StringEquals", variable = "aws:SourceAccount", values = [var.account_id] },
      ]
    },
  ]
}

# Bucket de access logs del ALB (SSE-S3: el ALB no soporta SSE-KMS)
module "alb_logs" {
  source         = "../log_bucket"
  bucket_name    = "${var.name}-alb-logs-${var.account_id}"
  kms_key_arn    = null
  retention_days = var.retention_days
  extra_policy_statements = [
    {
      sid            = "AlbWrite"
      actions        = ["s3:PutObject"]
      resources      = ["BUCKET_ARN/alb/AWSLogs/${var.account_id}/*"]
      principal_type = "AWS"
      principals     = [data.aws_elb_service_account.this.arn]
    },
  ]
}

resource "aws_cloudtrail" "this" {
  count                         = var.enable_cloudtrail ? 1 : 0
  name                          = var.cloudtrail_name
  s3_bucket_name                = module.logs.bucket_id
  s3_key_prefix                 = "cloudtrail"
  kms_key_id                    = var.data_key_arn
  is_multi_region_trail         = true
  include_global_service_events = true
  enable_log_file_validation    = true
  enable_logging                = true
  depends_on                    = [module.logs]
}

output "logs_bucket_id" { value = module.logs.bucket_id }
output "logs_bucket_arn" { value = module.logs.bucket_arn }
output "alb_logs_bucket_id" { value = module.alb_logs.bucket_id }
output "cloudtrail_arn" { value = var.enable_cloudtrail ? aws_cloudtrail.this[0].arn : null }
