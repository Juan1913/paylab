data "azurerm_client_config" "current" {}

locals {
  name                = var.project_name
  use_aks             = var.compute == "aks" && coalesce(var.enable_aks, true)
  use_aca             = var.compute == "container_apps"
  enable_app_gateway  = coalesce(var.enable_app_gateway, !var.use_emulator)
  enable_flow_logs    = coalesce(var.enable_flow_logs, !var.use_emulator)
  enable_activity_log = coalesce(var.enable_activity_log, !var.use_emulator)
  enable_acr          = coalesce(var.enable_acr, !var.use_emulator)
  enable_nat          = coalesce(var.enable_nat, !var.use_emulator)
  enable_private_dns  = coalesce(var.enable_private_dns, !var.use_emulator)
  tags = {
    paylab  = "true"
    project = var.project_name
    managed = "opentofu"
  }
}

resource "azurerm_resource_group" "this" {
  name     = "${local.name}-rg"
  location = var.region
  tags     = local.tags
}

module "network" {
  source              = "./modules/network"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
  vnet_cidr           = var.vnet_cidr
  ingress_cidrs       = var.app_gateway_ingress_cidrs
  cde_ports           = var.cde_ports
  enable_nat          = local.enable_nat
}

module "identity" {
  source              = "./modules/identity"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
}

module "data" {
  source              = "./modules/data"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
  tenant_id           = var.tenant_id
  vnet_id             = module.network.vnet_id
  delegated_subnet_id = module.network.subnet_ids.cde_db
  sku_name            = var.pg_sku_name
  enable_private_dns  = local.enable_private_dns
}

module "keyvault" {
  source              = "./modules/keyvault"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
  tenant_id           = var.tenant_id
  deployer_object_id  = data.azurerm_client_config.current.object_id
  admin_ip_cidrs      = var.admin_ip_cidrs
  allowed_subnet_ids  = [module.network.subnet_ids.app, module.network.subnet_ids.aca, module.network.subnet_ids.cde, module.network.subnet_ids.public]
  expiration_date     = var.secret_expiration_date
  merchants           = var.merchants
  key_type            = var.use_emulator ? "RSA" : "RSA-HSM"
  db_password         = module.data.admin_password
}

module "messaging" {
  source              = "./modules/messaging"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
  sku                 = var.servicebus_sku
}

module "logging" {
  source              = "./modules/logging"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
  subscription_id     = var.subscription_id
  retention_days      = var.log_retention_days
  admin_ip_cidrs      = var.admin_ip_cidrs
  allowed_subnet_ids  = [module.network.subnet_ids.app, module.network.subnet_ids.aca]
  enable_activity_log = local.enable_activity_log
  diagnostic_targets = merge(
    {
      keyvault   = module.keyvault.id
      servicebus = module.messaging.namespace_id
      postgres   = module.data.server_id
    },
    local.enable_app_gateway ? { appgw = module.edge[0].id } : {},
  )
}

# VNet flow logs (los flow logs de NSG estan en retirada); requieren Network Watcher
data "azurerm_network_watcher" "this" {
  count               = local.enable_flow_logs ? 1 : 0
  name                = "NetworkWatcher_${var.region}"
  resource_group_name = "NetworkWatcherRG"
}

resource "azurerm_network_watcher_flow_log" "vnet" {
  count                = local.enable_flow_logs ? 1 : 0
  name                 = "${local.name}-vnet-flow"
  network_watcher_name = data.azurerm_network_watcher.this[0].name
  resource_group_name  = data.azurerm_network_watcher.this[0].resource_group_name
  target_resource_id   = module.network.vnet_id
  storage_account_id   = module.logging.storage_account_id
  enabled              = true
  version              = 2
  tags                 = local.tags

  retention_policy {
    enabled = true
    days    = var.log_retention_days
  }

  traffic_analytics {
    enabled               = true
    workspace_id          = module.logging.workspace_guid
    workspace_region      = var.region
    workspace_resource_id = module.logging.workspace_id
    interval_in_minutes   = 10
  }
}

resource "azurerm_container_registry" "this" {
  count                         = local.enable_acr ? 1 : 0
  name                          = "${local.name}acr${substr(md5(azurerm_resource_group.this.id), 0, 6)}"
  resource_group_name           = azurerm_resource_group.this.name
  location                      = var.region
  sku                           = "Basic"
  admin_enabled                 = false
  anonymous_pull_enabled        = false
  public_network_access_enabled = true # Premium es necesario para endpoints privados
  tags                          = local.tags
}

module "compute_aca" {
  count               = local.use_aca ? 1 : 0
  source              = "./modules/compute_aca"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
  subnet_id           = module.network.subnet_ids.aca
  workspace_id        = module.logging.workspace_id
  identities          = module.identity.svc
  images              = var.images
  registry_server     = local.enable_acr ? azurerm_container_registry.this[0].login_server : null
  key_vault_uri       = module.keyvault.uri
  secret_ids = {
    db       = module.keyvault.db_secret_id
    platform = module.keyvault.platform_secret_ids
    merchant = module.keyvault.merchant_secret_ids
  }
  db_fqdn             = module.data.fqdn
  servicebus_endpoint = module.messaging.endpoint
  queue_name          = module.messaging.queue_name
  vault_key_id        = module.keyvault.vault_key_id
  depends_on          = [azurerm_role_assignment.svc]
}

module "compute_aks" {
  count               = local.use_aks ? 1 : 0
  source              = "./modules/compute_aks"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
  tenant_id           = var.tenant_id
  app_subnet_id       = module.network.subnet_ids.app
  cde_subnet_id       = module.network.subnet_ids.cde
  workspace_id        = module.logging.workspace_id
  kubernetes_version  = var.aks_kubernetes_version
  private_cluster     = var.aks_private_cluster
  vm_size             = var.aks_node_vm_size
  enable_nat          = local.enable_nat
}

locals {
  aks_ingress_ip = cidrhost(module.network.subnet_cidrs.app, var.aks_ingress_ip_index)
}

module "edge" {
  count               = local.enable_app_gateway ? 1 : 0
  source              = "./modules/edge"
  name                = local.name
  location            = var.region
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
  subnet_id           = module.network.subnet_ids.public
  identity_id         = module.identity.svc["appgw"].id
  cert_secret_id      = module.keyvault.gateway_cert_secret_id
  rate_limit_per_min  = 600

  # Container Apps: ILB del entorno por HTTPS con Host = FQDN de core. AKS: Service interno con IP fija en la subred app.
  backend_ips       = local.use_aca ? [module.compute_aca[0].environment_static_ip] : [local.aks_ingress_ip]
  backend_host_name = local.use_aca ? module.compute_aca[0].core_fqdn : null
  backend_protocol  = local.use_aca ? "Https" : "Http"
  backend_port      = local.use_aca ? 443 : 8080
  probe_path        = local.use_aca ? "/" : "/actuator/health/readiness"
  probe_port        = local.use_aca ? null : 8081
  depends_on        = [azurerm_role_assignment.appgw_cert]
}
