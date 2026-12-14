# Con use_emulator=true el provider apunta a LocalStack for Azure via metadata_host
# (patron de la guia oficial de Terraform de LocalStack: azurerm con subscription_id de relleno y
# metadata_host="localhost.localstack.cloud:4566"). Ver README: la autenticacion contra el emulador
# y el TLS del metadata_host dentro de la red de compose estan NO VERIFICADOS.
provider "azurerm" {
  features {
    key_vault {
      purge_soft_delete_on_destroy    = false # purge protection activa: no se purga
      recover_soft_deleted_key_vaults = true
    }
    resource_group {
      prevent_deletion_if_contains_resources = false # laboratorio: destruir todo
    }
  }

  subscription_id = var.subscription_id
  tenant_id       = var.tenant_id

  metadata_host                   = var.use_emulator ? var.emulator_endpoint : null
  resource_provider_registrations = var.use_emulator ? "none" : "core"
  storage_use_azuread             = true
}
