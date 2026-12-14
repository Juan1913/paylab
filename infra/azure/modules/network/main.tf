variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }
variable "vnet_cidr" { type = string }
variable "ingress_cidrs" { type = list(string) }
variable "cde_ports" { type = list(number) }
variable "enable_nat" { type = bool }

locals {
  cidr = {
    public = cidrsubnet(var.vnet_cidr, 8, 0)  # Application Gateway
    app    = cidrsubnet(var.vnet_cidr, 8, 10) # nodos AKS / servicios app
    aca    = cidrsubnet(var.vnet_cidr, 7, 6)  # /23 delegado a Container Apps
    cde    = cidrsubnet(var.vnet_cidr, 8, 20) # zona del titular de tarjeta
    cde_db = cidrsubnet(var.vnet_cidr, 8, 21) # PostgreSQL flexible (delegada)
  }
  app_internal_ports = ["8080", "9200", "9300"]
  cde_ports          = [for p in var.cde_ports : tostring(p)]

  # nsg => { regla => {...} }. Menor numero = mayor prioridad. Se cierra con denegar-todo explicito.
  rules = {
    public = {
      in_https         = { p = 100, dir = "Inbound", acc = "Allow", src = var.ingress_cidrs, dst = ["*"], ports = ["443"] }
      in_gatewaymgr    = { p = 110, dir = "Inbound", acc = "Allow", src = ["GatewayManager"], dst = ["*"], ports = ["65200-65535"] }
      in_azurelb       = { p = 120, dir = "Inbound", acc = "Allow", src = ["AzureLoadBalancer"], dst = ["*"], ports = ["*"] }
      in_deny          = { p = 4000, dir = "Inbound", acc = "Deny", src = ["*"], dst = ["*"], ports = ["*"] }
      out_app          = { p = 100, dir = "Outbound", acc = "Allow", src = ["*"], dst = [local.cidr.app, local.cidr.aca], ports = ["443", "8080", "8081"] }
      out_keyvault     = { p = 110, dir = "Outbound", acc = "Allow", src = ["*"], dst = ["AzureKeyVault"], ports = ["443"] }
      out_aad          = { p = 120, dir = "Outbound", acc = "Allow", src = ["*"], dst = ["AzureActiveDirectory"], ports = ["443"] }
      out_deny_default = { p = 4000, dir = "Outbound", acc = "Deny", src = ["*"], dst = ["*"], ports = ["*"] }
    }
    app = {
      in_gateway   = { p = 100, dir = "Inbound", acc = "Allow", src = [local.cidr.public], dst = ["*"], ports = ["443", "8080", "8081"] }
      in_internal  = { p = 110, dir = "Inbound", acc = "Allow", src = [local.cidr.app, local.cidr.aca], dst = ["*"], ports = concat(local.app_internal_ports, ["443"]) }
      in_azurelb   = { p = 120, dir = "Inbound", acc = "Allow", src = ["AzureLoadBalancer"], dst = ["*"], ports = ["*"] }
      in_deny      = { p = 4000, dir = "Inbound", acc = "Deny", src = ["*"], dst = ["*"], ports = ["*"] }
      out_cde      = { p = 100, dir = "Outbound", acc = "Allow", src = ["*"], dst = [local.cidr.cde], ports = local.cde_ports }
      out_db       = { p = 110, dir = "Outbound", acc = "Allow", src = ["*"], dst = [local.cidr.cde_db], ports = ["5432"] }
      out_internal = { p = 120, dir = "Outbound", acc = "Allow", src = ["*"], dst = [local.cidr.app, local.cidr.aca], ports = concat(local.app_internal_ports, ["443"]) }
      out_https    = { p = 130, dir = "Outbound", acc = "Allow", src = ["*"], dst = ["Internet"], ports = ["443"] } # unica salida: HTTPS via NAT
      out_deny     = { p = 4000, dir = "Outbound", acc = "Deny", src = ["*"], dst = ["*"], ports = ["*"] }
    }
    cde = {
      in_app       = { p = 100, dir = "Inbound", acc = "Allow", src = [local.cidr.app, local.cidr.aca], dst = ["*"], ports = local.cde_ports }
      in_azurelb   = { p = 110, dir = "Inbound", acc = "Allow", src = ["AzureLoadBalancer"], dst = ["*"], ports = ["*"] }
      in_deny      = { p = 4000, dir = "Inbound", acc = "Deny", src = ["*"], dst = ["*"], ports = ["*"] }
      out_db       = { p = 100, dir = "Outbound", acc = "Allow", src = ["*"], dst = [local.cidr.cde_db], ports = ["5432"] }
      out_keyvault = { p = 110, dir = "Outbound", acc = "Allow", src = ["*"], dst = ["AzureKeyVault"], ports = ["443"] }
      out_monitor  = { p = 120, dir = "Outbound", acc = "Allow", src = ["*"], dst = ["AzureMonitor"], ports = ["443"] }
      out_deny     = { p = 4000, dir = "Outbound", acc = "Deny", src = ["*"], dst = ["*"], ports = ["*"] } # sin salida a internet
    }
    db = {
      in_app  = { p = 100, dir = "Inbound", acc = "Allow", src = [local.cidr.app, local.cidr.aca, local.cidr.cde], dst = ["*"], ports = ["5432"] }
      in_deny = { p = 4000, dir = "Inbound", acc = "Deny", src = ["*"], dst = ["*"], ports = ["*"] }
    }
  }
  flat_rules = merge([for nsg, rs in local.rules : { for r, v in rs : "${nsg}.${r}" => merge(v, { nsg = nsg, rule = r }) }]...)
}

resource "azurerm_virtual_network" "this" {
  name                = "${var.name}-vnet"
  location            = var.location
  resource_group_name = var.resource_group_name
  address_space       = [var.vnet_cidr]
  tags                = var.tags
}

resource "azurerm_subnet" "public" {
  name                 = "public"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [local.cidr.public]
}

resource "azurerm_subnet" "app" {
  name                 = "app"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [local.cidr.app]
  service_endpoints    = ["Microsoft.KeyVault", "Microsoft.Storage", "Microsoft.ServiceBus"]
}

resource "azurerm_subnet" "aca" {
  name                 = "aca"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [local.cidr.aca]
  service_endpoints    = ["Microsoft.KeyVault", "Microsoft.Storage", "Microsoft.ServiceBus"]

  delegation {
    name = "aca"
    service_delegation {
      name    = "Microsoft.App/environments"
      actions = ["Microsoft.Network/virtualNetworks/subnets/join/action"]
    }
  }
}

resource "azurerm_subnet" "cde" {
  name                 = "cde"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [local.cidr.cde]

  default_outbound_access_enabled = false
  service_endpoints               = ["Microsoft.KeyVault"]
}

resource "azurerm_subnet" "cde_db" {
  name                 = "cde-db"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [local.cidr.cde_db]

  default_outbound_access_enabled = false

  delegation {
    name = "pg"
    service_delegation {
      name    = "Microsoft.DBforPostgreSQL/flexibleServers"
      actions = ["Microsoft.Network/virtualNetworks/subnets/join/action"]
    }
  }
}

resource "azurerm_network_security_group" "this" {
  for_each            = toset(["public", "app", "cde", "db"])
  name                = "${var.name}-nsg-${each.key}"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_network_security_rule" "this" {
  for_each                    = local.flat_rules
  name                        = each.value.rule
  resource_group_name         = var.resource_group_name
  network_security_group_name = azurerm_network_security_group.this[each.value.nsg].name
  priority                    = each.value.p
  direction                   = each.value.dir
  access                      = each.value.acc
  protocol                    = "Tcp"
  source_port_range           = "*"
  destination_port_ranges     = each.value.ports
  # Un service tag solo puede ir en el campo singular
  source_address_prefix        = length(each.value.src) == 1 ? each.value.src[0] : null
  source_address_prefixes      = length(each.value.src) > 1 ? each.value.src : null
  destination_address_prefix   = length(each.value.dst) == 1 ? each.value.dst[0] : null
  destination_address_prefixes = length(each.value.dst) > 1 ? each.value.dst : null
}

resource "azurerm_subnet_network_security_group_association" "public" {
  subnet_id                 = azurerm_subnet.public.id
  network_security_group_id = azurerm_network_security_group.this["public"].id
  depends_on                = [azurerm_network_security_rule.this]
}

resource "azurerm_subnet_network_security_group_association" "app" {
  subnet_id                 = azurerm_subnet.app.id
  network_security_group_id = azurerm_network_security_group.this["app"].id
  depends_on                = [azurerm_network_security_rule.this]
}

resource "azurerm_subnet_network_security_group_association" "aca" {
  subnet_id                 = azurerm_subnet.aca.id
  network_security_group_id = azurerm_network_security_group.this["app"].id
  depends_on                = [azurerm_network_security_rule.this]
}

resource "azurerm_subnet_network_security_group_association" "cde" {
  subnet_id                 = azurerm_subnet.cde.id
  network_security_group_id = azurerm_network_security_group.this["cde"].id
  depends_on                = [azurerm_network_security_rule.this]
}

resource "azurerm_subnet_network_security_group_association" "cde_db" {
  subnet_id                 = azurerm_subnet.cde_db.id
  network_security_group_id = azurerm_network_security_group.this["db"].id
  depends_on                = [azurerm_network_security_rule.this]
}

# Salida de la zona app via NAT. Las subredes cde/cde_db no tienen NAT ni ruta a internet
# (default_outbound_access_enabled=false).
resource "azurerm_public_ip" "nat" {
  count               = var.enable_nat ? 1 : 0
  name                = "${var.name}-nat-ip"
  location            = var.location
  resource_group_name = var.resource_group_name
  allocation_method   = "Static"
  sku                 = "Standard"
  tags                = var.tags
}

resource "azurerm_nat_gateway" "this" {
  count               = var.enable_nat ? 1 : 0
  name                = "${var.name}-nat"
  location            = var.location
  resource_group_name = var.resource_group_name
  sku_name            = "Standard"
  tags                = var.tags
}

resource "azurerm_nat_gateway_public_ip_association" "this" {
  count                = var.enable_nat ? 1 : 0
  nat_gateway_id       = azurerm_nat_gateway.this[0].id
  public_ip_address_id = azurerm_public_ip.nat[0].id
}

resource "azurerm_subnet_nat_gateway_association" "app" {
  count          = var.enable_nat ? 1 : 0
  subnet_id      = azurerm_subnet.app.id
  nat_gateway_id = azurerm_nat_gateway.this[0].id
}

resource "azurerm_subnet_nat_gateway_association" "aca" {
  count          = var.enable_nat ? 1 : 0
  subnet_id      = azurerm_subnet.aca.id
  nat_gateway_id = azurerm_nat_gateway.this[0].id
}

output "vnet_id" { value = azurerm_virtual_network.this.id }
output "vnet_name" { value = azurerm_virtual_network.this.name }
output "subnet_ids" {
  value = {
    public = azurerm_subnet.public.id
    app    = azurerm_subnet.app.id
    aca    = azurerm_subnet.aca.id
    cde    = azurerm_subnet.cde.id
    cde_db = azurerm_subnet.cde_db.id
  }
}
output "subnet_cidrs" { value = local.cidr }
output "nsg_ids" { value = { for k, v in azurerm_network_security_group.this : k => v.id } }
