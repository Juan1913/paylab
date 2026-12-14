output "provider" { value = "azure" }
output "compute" { value = var.compute }
output "region" { value = var.region }
output "resource_group" { value = azurerm_resource_group.this.name }

output "vnet_id" { value = module.network.vnet_id }
output "subnets" { value = module.network.subnet_ids }

output "app_gateway_public_ip" {
  description = "Endpoint HTTPS del Application Gateway (certificado autofirmado)."
  value       = local.enable_app_gateway ? module.edge[0].public_ip : null
}

output "key_vault_name" { value = module.keyvault.name }
output "key_vault_uri" { value = module.keyvault.uri }
output "vault_key_id" {
  description = "Llave de la boveda de tokens (Key Vault)."
  value       = module.keyvault.vault_key_id
}

output "postgres_fqdn" { value = module.data.fqdn }
output "servicebus_namespace" { value = module.messaging.namespace_name }
output "webhook_queue_name" { value = module.messaging.queue_name }
output "webhook_dead_letter_path" { value = module.messaging.dead_letter_path }
output "log_storage_account" { value = module.logging.storage_account_name }
output "log_analytics_workspace" { value = module.logging.workspace_name }

output "auditor_identity" {
  description = "Identidad administrada con Reader + Security Reader a nivel de suscripcion."
  value       = module.identity.auditor
}
output "container_app_names" { value = local.use_aca ? module.compute_aca[0].app_names : [] }
output "aks_cluster_name" { value = local.use_aks ? module.compute_aks[0].cluster_name : null }
output "aks_ingress_ip" {
  description = "IP fija a usar en el Service interno de core (annotation service.beta.kubernetes.io/azure-load-balancer-ipv4)."
  value       = local.use_aks ? local.aks_ingress_ip : null
}

output "resources" {
  value = [
    { type = "azurerm_resource_group", name = "main", id = azurerm_resource_group.this.id },
    { type = "azurerm_virtual_network", name = "main", id = module.network.vnet_id },
    { type = "azurerm_key_vault", name = "main", id = module.keyvault.id },
    { type = "azurerm_postgresql_flexible_server", name = "db", id = module.data.server_id },
    { type = "azurerm_servicebus_queue", name = "webhooks", id = module.messaging.queue_id },
    { type = "azurerm_storage_account", name = "logs", id = module.logging.storage_account_id },
  ]
}
