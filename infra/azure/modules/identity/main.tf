variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }

# Una identidad administrada por servicio (minimo privilegio: los roles se asignan en el raiz)
resource "azurerm_user_assigned_identity" "svc" {
  for_each            = toset(["core", "acquirer", "merchantsim", "control", "appgw"])
  name                = "${var.name}-${each.key}-id"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

# Identidad de auditoria (solo Reader): util si el escaner corre dentro de Azure
resource "azurerm_user_assigned_identity" "auditor" {
  name                = "${var.name}-auditor-id"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

output "svc" {
  value = { for k, v in azurerm_user_assigned_identity.svc : k => { id = v.id, principal_id = v.principal_id, client_id = v.client_id } }
}
output "auditor" {
  value = {
    id           = azurerm_user_assigned_identity.auditor.id
    principal_id = azurerm_user_assigned_identity.auditor.principal_id
    client_id    = azurerm_user_assigned_identity.auditor.client_id
  }
}
