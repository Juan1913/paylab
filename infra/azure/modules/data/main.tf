variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }
variable "tenant_id" { type = string }
variable "vnet_id" { type = string }
variable "delegated_subnet_id" { type = string }
variable "sku_name" { type = string }
variable "enable_private_dns" { type = bool }

resource "random_password" "db" {
  length  = 32
  special = false
}

resource "random_string" "suffix" {
  length  = 5
  upper   = false
  special = false
}

# DNS privado: requisito del acceso privado (VNet integration) de PostgreSQL flexible
resource "azurerm_private_dns_zone" "pg" {
  count               = var.enable_private_dns ? 1 : 0
  name                = "${var.name}.private.postgres.database.azure.com"
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_private_dns_zone_virtual_network_link" "pg" {
  count                 = var.enable_private_dns ? 1 : 0
  name                  = "${var.name}-pg-link"
  resource_group_name   = var.resource_group_name
  private_dns_zone_name = azurerm_private_dns_zone.pg[0].name
  virtual_network_id    = var.vnet_id
  tags                  = var.tags
}

resource "azurerm_postgresql_flexible_server" "this" {
  name                = "${var.name}-pg-${random_string.suffix.result}"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags

  version                       = "16"
  sku_name                      = var.sku_name
  storage_mb                    = 32768
  zone                          = "1"
  backup_retention_days         = 7
  geo_redundant_backup_enabled  = false
  auto_grow_enabled             = false
  administrator_login           = "paylab"
  administrator_password        = random_password.db.result
  delegated_subnet_id           = var.delegated_subnet_id
  private_dns_zone_id           = var.enable_private_dns ? azurerm_private_dns_zone.pg[0].id : null
  public_network_access_enabled = false

  authentication {
    active_directory_auth_enabled = true
    password_auth_enabled         = true
    tenant_id                     = var.tenant_id
  }

  depends_on = [azurerm_private_dns_zone_virtual_network_link.pg]
}

resource "azurerm_postgresql_flexible_server_database" "paylab" {
  name      = "paylab"
  server_id = azurerm_postgresql_flexible_server.this.id
  charset   = "UTF8"
  collation = "en_US.utf8"
}

resource "azurerm_postgresql_flexible_server_configuration" "this" {
  for_each = {
    require_secure_transport   = "on"
    "ssl_min_protocol_version" = "TLSv1.2"
    log_connections            = "on"
    log_disconnections         = "on"
    log_statement              = "ddl"
  }
  name      = each.key
  server_id = azurerm_postgresql_flexible_server.this.id
  value     = each.value
}

output "server_id" { value = azurerm_postgresql_flexible_server.this.id }
output "server_name" { value = azurerm_postgresql_flexible_server.this.name }
output "fqdn" { value = azurerm_postgresql_flexible_server.this.fqdn }
output "admin_login" { value = azurerm_postgresql_flexible_server.this.administrator_login }
output "admin_password" {
  value     = random_password.db.result
  sensitive = true
}
