variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }
variable "subscription_id" { type = string }
variable "retention_days" { type = number }
variable "admin_ip_cidrs" { type = list(string) }
variable "allowed_subnet_ids" { type = list(string) }
variable "diagnostic_targets" {
  description = "nombre => resource id. Las claves deben ser conocidas en plan."
  type        = map(string)
}
variable "enable_activity_log" { type = bool }

resource "random_string" "suffix" {
  length  = 6
  upper   = false
  special = false
}

resource "azurerm_log_analytics_workspace" "this" {
  name                = "${var.name}-law"
  location            = var.location
  resource_group_name = var.resource_group_name
  sku                 = "PerGB2018"
  retention_in_days   = max(30, min(730, var.retention_days))
  tags                = var.tags
}

# Storage de logs: solo HTTPS, TLS 1.2, sin acceso publico ni claves compartidas
resource "azurerm_storage_account" "logs" {
  name                = "${var.name}logs${random_string.suffix.result}"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags

  account_tier                      = "Standard"
  account_replication_type          = "GRS"
  account_kind                      = "StorageV2"
  https_traffic_only_enabled        = true
  min_tls_version                   = "TLS1_2"
  allow_nested_items_to_be_public   = false
  shared_access_key_enabled         = false
  default_to_oauth_authentication   = true
  infrastructure_encryption_enabled = true
  cross_tenant_replication_enabled  = false

  blob_properties {
    versioning_enabled = true
    delete_retention_policy {
      days = 30
    }
    container_delete_retention_policy {
      days = 30
    }
  }

  network_rules {
    default_action             = "Deny"
    bypass                     = ["AzureServices", "Logging", "Metrics"]
    ip_rules                   = var.admin_ip_cidrs
    virtual_network_subnet_ids = var.allowed_subnet_ids
  }
}

resource "azurerm_storage_container" "logs" {
  name                  = "logs"
  storage_account_id    = azurerm_storage_account.logs.id
  container_access_type = "private"
}

resource "azurerm_storage_management_policy" "retention" {
  storage_account_id = azurerm_storage_account.logs.id
  rule {
    name    = "retencion"
    enabled = true
    filters {
      blob_types   = ["blockBlob"]
      prefix_match = ["logs/"]
    }
    actions {
      base_blob {
        delete_after_days_since_modification_greater_than = var.retention_days
      }
      version {
        delete_after_days_since_creation = var.retention_days
      }
    }
  }
}

resource "azurerm_monitor_diagnostic_setting" "resource" {
  for_each                   = var.diagnostic_targets
  name                       = "${var.name}-diag"
  target_resource_id         = each.value
  log_analytics_workspace_id = azurerm_log_analytics_workspace.this.id
  storage_account_id         = azurerm_storage_account.logs.id

  enabled_log {
    category_group = "allLogs"
  }
  enabled_metric {
    category = "AllMetrics"
  }
}

# Activity Log de la suscripcion
resource "azurerm_monitor_diagnostic_setting" "activity" {
  count                      = var.enable_activity_log ? 1 : 0
  name                       = "${var.name}-activity-log"
  target_resource_id         = "/subscriptions/${var.subscription_id}"
  log_analytics_workspace_id = azurerm_log_analytics_workspace.this.id
  storage_account_id         = azurerm_storage_account.logs.id

  dynamic "enabled_log" {
    for_each = ["Administrative", "Security", "ServiceHealth", "Alert", "Recommendation", "Policy", "Autoscale", "ResourceHealth"]
    content {
      category = enabled_log.value
    }
  }
}

output "workspace_id" { value = azurerm_log_analytics_workspace.this.id }
output "workspace_name" { value = azurerm_log_analytics_workspace.this.name }
output "storage_account_id" { value = azurerm_storage_account.logs.id }
output "storage_account_name" { value = azurerm_storage_account.logs.name }
output "workspace_guid" { value = azurerm_log_analytics_workspace.this.workspace_id }
