variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }
variable "tenant_id" { type = string }
variable "deployer_object_id" { type = string }
variable "admin_ip_cidrs" { type = list(string) }
variable "allowed_subnet_ids" { type = list(string) }
variable "expiration_date" { type = string }
variable "merchants" { type = list(string) }
variable "key_type" {
  description = "RSA-HSM (Key Vault premium, HSM) en nube real; RSA con emulador (LocalStack rechaza llaves *-HSM)."
  type        = string
}
variable "db_password" {
  type      = string
  sensitive = true
}

resource "random_string" "suffix" {
  length  = 5
  upper   = false
  special = false
}

resource "azurerm_key_vault" "this" {
  name                = "${var.name}-kv-${random_string.suffix.result}"
  location            = var.location
  resource_group_name = var.resource_group_name
  tenant_id           = var.tenant_id
  sku_name            = "premium"
  tags                = var.tags

  rbac_authorization_enabled    = true
  purge_protection_enabled      = true
  soft_delete_retention_days    = 90
  public_network_access_enabled = true # con network_acls Deny: solo admin_ip_cidrs y subredes listadas

  network_acls {
    default_action             = "Deny"
    bypass                     = "AzureServices"
    ip_rules                   = var.admin_ip_cidrs
    virtual_network_subnet_ids = var.allowed_subnet_ids
  }
}

# El desplegador necesita gestionar secretos/llaves/certificados durante el apply
resource "azurerm_role_assignment" "deployer" {
  for_each             = toset(["Key Vault Secrets Officer", "Key Vault Crypto Officer", "Key Vault Certificates Officer"])
  scope                = azurerm_key_vault.this.id
  role_definition_name = each.key
  principal_id         = var.deployer_object_id
}

# Llave de la boveda de tokens (envolver/desenvolver; rotacion automatica)
resource "azurerm_key_vault_key" "vault" {
  name            = "token-vault"
  key_vault_id    = azurerm_key_vault.this.id
  key_type        = var.key_type
  key_size        = 3072
  key_opts        = ["wrapKey", "unwrapKey"]
  expiration_date = var.expiration_date
  tags            = var.tags

  rotation_policy {
    automatic {
      time_before_expiry = "P30D"
    }
    expire_after         = "P1Y"
    notify_before_expiry = "P29D"
  }

  depends_on = [azurerm_role_assignment.deployer]
}

resource "azurerm_key_vault_secret" "db" {
  name            = "db-password"
  value           = var.db_password
  key_vault_id    = azurerm_key_vault.this.id
  content_type    = "text/plain"
  expiration_date = var.expiration_date
  tags            = var.tags
  depends_on      = [azurerm_role_assignment.deployer]
}

resource "random_id" "merchant_key" {
  for_each    = toset(var.merchants)
  byte_length = 24
}

resource "azurerm_key_vault_secret" "merchant" {
  for_each        = toset(var.merchants)
  name            = "merchant-${each.key}"
  value           = jsonencode({ api_key = "lab_sk_${random_id.merchant_key[each.key].hex}" })
  key_vault_id    = azurerm_key_vault.this.id
  content_type    = "application/json"
  expiration_date = var.expiration_date
  tags            = var.tags
  depends_on      = [azurerm_role_assignment.deployer]
}

resource "random_id" "platform" {
  for_each    = toset(["checkout", "admin", "control"])
  byte_length = 24
}

resource "azurerm_key_vault_secret" "platform" {
  for_each        = toset(["checkout", "admin", "control"])
  name            = "platform-${each.key}"
  value           = "lab_${random_id.platform[each.key].hex}"
  key_vault_id    = azurerm_key_vault.this.id
  content_type    = "text/plain"
  expiration_date = var.expiration_date
  tags            = var.tags
  depends_on      = [azurerm_role_assignment.deployer]
}

# Certificado autofirmado de laboratorio para el Application Gateway (emisor Self)
resource "azurerm_key_vault_certificate" "gateway" {
  name         = "gateway-lab-tls"
  key_vault_id = azurerm_key_vault.this.id
  tags         = var.tags

  certificate_policy {
    issuer_parameters {
      name = "Self"
    }
    key_properties {
      exportable = true
      key_size   = 2048
      key_type   = "RSA"
      reuse_key  = true
    }
    secret_properties {
      content_type = "application/x-pkcs12"
    }
    x509_certificate_properties {
      subject            = "CN=${var.name}.lab.local"
      validity_in_months = 12
      key_usage          = ["digitalSignature", "keyEncipherment"]
      extended_key_usage = ["1.3.6.1.5.5.7.3.1"]
      subject_alternative_names {
        dns_names = ["${var.name}.lab.local"]
      }
    }
  }
  depends_on = [azurerm_role_assignment.deployer]
}

output "id" { value = azurerm_key_vault.this.id }
output "name" { value = azurerm_key_vault.this.name }
output "uri" { value = azurerm_key_vault.this.vault_uri }
output "vault_key_id" { value = azurerm_key_vault_key.vault.id }
output "vault_key_resource_id" { value = azurerm_key_vault_key.vault.resource_versionless_id }
output "db_secret_id" { value = azurerm_key_vault_secret.db.id }
output "db_secret_resource_id" { value = azurerm_key_vault_secret.db.resource_versionless_id }
output "merchant_secret_ids" { value = { for k, s in azurerm_key_vault_secret.merchant : k => s.versionless_id } }
output "merchant_secret_resource_ids" { value = { for k, s in azurerm_key_vault_secret.merchant : k => s.resource_versionless_id } }
output "platform_secret_ids" { value = { for k, s in azurerm_key_vault_secret.platform : k => s.versionless_id } }
output "platform_secret_resource_ids" { value = { for k, s in azurerm_key_vault_secret.platform : k => s.resource_versionless_id } }
output "gateway_cert_secret_id" { value = azurerm_key_vault_certificate.gateway.versionless_secret_id }
