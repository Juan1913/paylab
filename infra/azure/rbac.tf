# Minimo privilegio: cada identidad solo recibe los roles y ambitos que usa.
locals {
  role_pairs = merge(
    {
      "core.crypto"     = { who = "core", role = "Key Vault Crypto User", scope = module.keyvault.vault_key_resource_id }
      "core.db"         = { who = "core", role = "Key Vault Secrets User", scope = module.keyvault.db_secret_resource_id }
      "core.checkout"   = { who = "core", role = "Key Vault Secrets User", scope = module.keyvault.platform_secret_resource_ids["checkout"] }
      "core.admin"      = { who = "core", role = "Key Vault Secrets User", scope = module.keyvault.platform_secret_resource_ids["admin"] }
      "core.sb_send"    = { who = "core", role = "Azure Service Bus Data Sender", scope = module.messaging.queue_id }
      "core.sb_recv"    = { who = "core", role = "Azure Service Bus Data Receiver", scope = module.messaging.queue_id }
      "control.control" = { who = "control", role = "Key Vault Secrets User", scope = module.keyvault.platform_secret_resource_ids["control"] }
      "control.admin"   = { who = "control", role = "Key Vault Secrets User", scope = module.keyvault.platform_secret_resource_ids["admin"] }
    },
    { for m in var.merchants : "merchantsim.${m}" => { who = "merchantsim", role = "Key Vault Secrets User", scope = module.keyvault.merchant_secret_resource_ids[m] } },
  )
  acr_pull = local.enable_acr ? toset(["core", "acquirer", "merchantsim", "control"]) : toset([])
}

resource "azurerm_role_assignment" "svc" {
  for_each             = local.role_pairs
  scope                = each.value.scope
  role_definition_name = each.value.role
  principal_id         = module.identity.svc[each.value.who].principal_id
}

resource "azurerm_role_assignment" "acr_pull" {
  for_each             = local.acr_pull
  scope                = azurerm_container_registry.this[0].id
  role_definition_name = "AcrPull"
  principal_id         = module.identity.svc[each.key].principal_id
}

# El Application Gateway lee su certificado (secreto) del Key Vault
resource "azurerm_role_assignment" "appgw_cert" {
  scope                = module.keyvault.id
  role_definition_name = "Key Vault Secrets User"
  principal_id         = module.identity.svc["appgw"].principal_id
}

# --- Auditoria: SOLO LECTURA (Reader + Security Reader). No leen secretos (plano de datos de Key Vault) ---
resource "azurerm_role_assignment" "auditor_reader_mi" {
  scope                = "/subscriptions/${var.subscription_id}"
  role_definition_name = "Reader"
  principal_id         = module.identity.auditor.principal_id
}

resource "azurerm_role_assignment" "auditor_security_reader_mi" {
  scope                = "/subscriptions/${var.subscription_id}"
  role_definition_name = "Security Reader"
  principal_id         = module.identity.auditor.principal_id
}

resource "azurerm_role_assignment" "auditor_reader" {
  for_each             = toset(var.auditor_principal_ids)
  scope                = "/subscriptions/${var.subscription_id}"
  role_definition_name = "Reader"
  principal_id         = each.value
}

resource "azurerm_role_assignment" "auditor_security_reader" {
  for_each             = toset(var.auditor_principal_ids)
  scope                = "/subscriptions/${var.subscription_id}"
  role_definition_name = "Security Reader"
  principal_id         = each.value
}
