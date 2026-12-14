variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }
variable "subnet_id" { type = string }
variable "workspace_id" { type = string }
variable "identities" {
  type = map(object({ id = string, principal_id = string, client_id = string }))
}
variable "images" { type = map(string) }
variable "registry_server" {
  description = "Login server de ACR (null = imagenes tal cual)."
  type        = string
  default     = null
}
variable "key_vault_uri" { type = string }
variable "secret_ids" {
  description = "IDs sin version de los secretos de Key Vault que se inyectan."
  type = object({
    db       = string
    platform = map(string)
    merchant = map(string)
  })
}
variable "db_fqdn" { type = string }
variable "servicebus_endpoint" { type = string }
variable "queue_name" { type = string }
variable "vault_key_id" { type = string }

locals {
  svc = {
    core        = { port = 8080, cpu = 0.5, mem = "1Gi", external = true }
    acquirer    = { port = 9100, cpu = 0.25, mem = "0.5Gi", external = false }
    merchantsim = { port = 9200, cpu = 0.25, mem = "0.5Gi", external = false }
    control     = { port = 9300, cpu = 0.25, mem = "0.5Gi", external = false }
  }
  merchant_keys = sort(keys(var.secret_ids.merchant))
  secrets = {
    core = {
      postgres-password = var.secret_ids.db
      checkout-secret   = var.secret_ids.platform["checkout"]
      admin-token       = var.secret_ids.platform["admin"]
    }
    acquirer    = {}
    merchantsim = { for i, k in local.merchant_keys : "merchant-${i + 1}" => var.secret_ids.merchant[k] }
    control = {
      control-token = var.secret_ids.platform["control"]
      admin-token   = var.secret_ids.platform["admin"]
    }
  }
  env_plain = {
    core = {
      DATABASE_URL         = "jdbc:postgresql://${var.db_fqdn}:5432/paylab?sslmode=require"
      POSTGRES_USER        = "paylab"
      ACQUIRER_URL         = "http://acquirer"
      PAYLAB_VAULT_KEY_URI = var.vault_key_id
      SERVICEBUS_ENDPOINT  = var.servicebus_endpoint
      WEBHOOK_QUEUE        = var.queue_name
      KEY_VAULT_URI        = var.key_vault_uri
    }
    acquirer    = {}
    merchantsim = { CORE_URL = "http://core" }
    control     = { CORE_ADMIN_URL = "http://core", MERCHANTSIM_URL = "http://merchantsim" }
  }
  env_secret = {
    core = {
      POSTGRES_PASSWORD = "postgres-password"
      CHECKOUT_SECRET   = "checkout-secret"
      LAB_ADMIN_TOKEN   = "admin-token"
    }
    acquirer    = {}
    merchantsim = { for i, k in local.merchant_keys : "MERCHANT_${i + 1}_CREDENTIALS" => "merchant-${i + 1}" }
    control = {
      LAB_CONTROL_TOKEN = "control-token"
      LAB_ADMIN_TOKEN   = "admin-token"
    }
  }
}

resource "azurerm_container_app_environment" "this" {
  name                           = "${var.name}-aca-env"
  location                       = var.location
  resource_group_name            = var.resource_group_name
  log_analytics_workspace_id     = var.workspace_id
  infrastructure_subnet_id       = var.subnet_id
  internal_load_balancer_enabled = true
  zone_redundancy_enabled        = true
  tags                           = var.tags

  workload_profile {
    name                  = "Consumption"
    workload_profile_type = "Consumption"
  }
}

resource "azurerm_container_app" "svc" {
  for_each                     = local.svc
  name                         = "${var.name}-${each.key}"
  container_app_environment_id = azurerm_container_app_environment.this.id
  resource_group_name          = var.resource_group_name
  revision_mode                = "Single"
  workload_profile_name        = "Consumption"
  tags                         = var.tags

  identity {
    type         = "UserAssigned"
    identity_ids = [var.identities[each.key].id]
  }

  dynamic "registry" {
    for_each = var.registry_server != null ? [1] : []
    content {
      server   = var.registry_server
      identity = var.identities[each.key].id
    }
  }

  dynamic "secret" {
    for_each = local.secrets[each.key]
    content {
      name                = secret.key
      key_vault_secret_id = secret.value
      identity            = var.identities[each.key].id
    }
  }

  ingress {
    external_enabled           = each.value.external # true = alcanzable por la VNet (ILB), nunca por internet
    target_port                = each.value.port
    transport                  = "auto"
    allow_insecure_connections = !each.value.external
    traffic_weight {
      latest_revision = true
      percentage      = 100
    }
  }

  template {
    min_replicas = 1
    max_replicas = 2

    container {
      name   = each.key
      image  = var.registry_server != null ? "${var.registry_server}/${var.images[each.key]}" : var.images[each.key]
      cpu    = each.value.cpu
      memory = each.value.mem

      dynamic "env" {
        for_each = local.env_plain[each.key]
        content {
          name  = env.key
          value = env.value
        }
      }
      dynamic "env" {
        for_each = local.env_secret[each.key]
        content {
          name        = env.key
          secret_name = env.value
        }
      }
      env {
        name  = "AZURE_CLIENT_ID"
        value = var.identities[each.key].client_id
      }
    }
  }
}

output "environment_id" { value = azurerm_container_app_environment.this.id }
output "environment_static_ip" { value = azurerm_container_app_environment.this.static_ip_address }
output "environment_default_domain" { value = azurerm_container_app_environment.this.default_domain }
output "core_fqdn" { value = azurerm_container_app.svc["core"].ingress[0].fqdn }
output "app_names" { value = [for k, a in azurerm_container_app.svc : a.name] }
