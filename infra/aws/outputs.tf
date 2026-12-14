output "provider" { value = "aws" }
output "compute" { value = var.compute }
output "region" { value = var.region }

output "vpc_id" { value = module.network.vpc_id }
output "subnets" {
  value = {
    public = module.network.public_subnet_ids
    app    = module.network.app_subnet_ids
    cde    = module.network.cde_subnet_ids
  }
}

output "alb_dns_name" {
  description = "Endpoint HTTPS del ALB (certificado autofirmado)."
  value       = var.enable_alb ? module.edge[0].alb_dns_name : null
}
output "web_acl_arn" { value = var.enable_alb ? module.edge[0].web_acl_arn : null }

output "kms_vault_key_id" { value = module.kms.vault_key_id }
output "kms_vault_key_arn" { value = module.kms.vault_key_arn }
output "kms_vault_key_alias" { value = module.kms.vault_key_alias }
output "kms_data_key_id" { value = module.kms.data_key_id }

output "db_endpoint" { value = module.data.endpoint_address }
output "db_secret_name" { value = module.secrets.db_secret_name }
output "merchant_secret_names" { value = module.secrets.merchant_secret_names }

output "webhook_queue_name" { value = module.messaging.webhook_queue_name }
output "webhook_queue_url" { value = module.messaging.webhook_queue_url }
output "webhook_dlq_name" { value = module.messaging.webhook_dlq_name }

output "logs_bucket" { value = module.logging.logs_bucket_id }
output "cloudtrail_arn" { value = module.logging.cloudtrail_arn }

output "auditor_role_arn" {
  description = "Rol de solo lectura para escaneres (usar con sts:AssumeRole y ExternalId)."
  value       = module.iam.auditor_role_arn
}
output "auditor_external_id" { value = var.auditor_external_id }

output "ecs_cluster_name" { value = local.use_ecs ? module.compute_ecs[0].cluster_name : null }
output "ecs_service_names" { value = local.use_ecs ? module.compute_ecs[0].service_names : [] }
output "ecs_task_definitions" { value = local.use_ecs ? module.compute_ecs[0].task_definition_arns : {} }
output "eks_cluster_name" { value = local.use_eks ? module.compute_eks[0].cluster_name : null }

# Para el plano de control: lista plana de recursos clave
output "resources" {
  value = [
    { type = "aws_vpc", name = "main", id = module.network.vpc_id },
    { type = "aws_kms_key", name = "vault", id = module.kms.vault_key_id },
    { type = "aws_db_instance", name = "db", id = module.data.identifier },
    { type = "aws_sqs_queue", name = "webhooks", id = module.messaging.webhook_queue_url },
    { type = "aws_s3_bucket", name = "logs", id = module.logging.logs_bucket_id },
    { type = "aws_iam_role", name = "auditor", id = module.iam.auditor_role_name },
  ]
}
