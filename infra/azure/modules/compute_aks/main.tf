variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }
variable "tenant_id" { type = string }
variable "app_subnet_id" { type = string }
variable "cde_subnet_id" { type = string }
variable "workspace_id" { type = string }
variable "kubernetes_version" {
  type    = string
  default = null
}
variable "private_cluster" { type = bool }
variable "vm_size" { type = string }
variable "enable_nat" { type = bool }

resource "azurerm_kubernetes_cluster" "this" {
  name                = "${var.name}-aks"
  location            = var.location
  resource_group_name = var.resource_group_name
  dns_prefix          = "${var.name}-aks"
  kubernetes_version  = var.kubernetes_version
  sku_tier            = "Free"
  tags                = var.tags

  private_cluster_enabled   = var.private_cluster
  local_account_disabled    = true
  oidc_issuer_enabled       = true
  workload_identity_enabled = true
  azure_policy_enabled      = true
  run_command_enabled       = false

  identity {
    type = "SystemAssigned"
  }

  azure_active_directory_role_based_access_control {
    azure_rbac_enabled = true
    tenant_id          = var.tenant_id
  }

  default_node_pool {
    name                        = "app"
    vm_size                     = var.vm_size
    node_count                  = 1
    vnet_subnet_id              = var.app_subnet_id
    zones                       = ["1", "2"]
    os_disk_type                = "Managed"
    temporary_name_for_rotation = "apptmp"
    node_labels                 = { zone = "app" }
    upgrade_settings {
      max_surge = "10%"
    }
  }

  network_profile {
    network_plugin    = "azure"
    network_policy    = "azure"
    load_balancer_sku = "standard"
    outbound_type     = var.enable_nat ? "userAssignedNATGateway" : "loadBalancer"
    service_cidr      = "172.16.0.0/16"
    dns_service_ip    = "172.16.0.10"
  }

  oms_agent {
    log_analytics_workspace_id      = var.workspace_id
    msi_auth_for_monitoring_enabled = true
  }

  key_vault_secrets_provider {
    secret_rotation_enabled = true
  }
}

# Pool dedicado a la zona CDE (taint: solo cargas del titular de tarjeta)
resource "azurerm_kubernetes_cluster_node_pool" "cde" {
  name                  = "cde"
  kubernetes_cluster_id = azurerm_kubernetes_cluster.this.id
  vm_size               = var.vm_size
  node_count            = 1
  vnet_subnet_id        = var.cde_subnet_id
  zones                 = ["1", "2"]
  node_labels           = { zone = "cde" }
  node_taints           = ["zone=cde:NoSchedule"]
  tags                  = var.tags
}

# La identidad del cluster necesita gestionar interfaces/LB en las subredes propias
resource "azurerm_role_assignment" "network" {
  for_each             = { app = var.app_subnet_id, cde = var.cde_subnet_id }
  scope                = each.value
  role_definition_name = "Network Contributor"
  principal_id         = azurerm_kubernetes_cluster.this.identity[0].principal_id
}

output "cluster_name" { value = azurerm_kubernetes_cluster.this.name }
output "cluster_id" { value = azurerm_kubernetes_cluster.this.id }
output "oidc_issuer_url" { value = azurerm_kubernetes_cluster.this.oidc_issuer_url }
