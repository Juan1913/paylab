variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }
variable "sku" { type = string }
variable "max_delivery_count" {
  type    = number
  default = 5
}

resource "random_string" "suffix" {
  length  = 5
  upper   = false
  special = false
}

resource "azurerm_servicebus_namespace" "this" {
  name                          = "${var.name}-sb-${random_string.suffix.result}"
  location                      = var.location
  resource_group_name           = var.resource_group_name
  sku                           = var.sku
  minimum_tls_version           = "1.2"
  local_auth_enabled            = false # solo Entra ID (RBAC), sin SAS
  public_network_access_enabled = true  # Standard no admite reglas de red; con Premium usar network_rule_set
  tags                          = var.tags
}

# Cola de webhooks con dead-letter: tras max_delivery_count entregas fallidas el mensaje va a
# la subcola $DeadLetterQueue (ruta: <cola>/$deadletterqueue).
resource "azurerm_servicebus_queue" "webhooks" {
  name                                 = "webhooks"
  namespace_id                         = azurerm_servicebus_namespace.this.id
  max_delivery_count                   = var.max_delivery_count
  dead_lettering_on_message_expiration = true
  lock_duration                        = "PT1M"
  default_message_ttl                  = "P4D"
}

output "namespace_id" { value = azurerm_servicebus_namespace.this.id }
output "namespace_name" { value = azurerm_servicebus_namespace.this.name }
output "queue_id" { value = azurerm_servicebus_queue.webhooks.id }
output "queue_name" { value = azurerm_servicebus_queue.webhooks.name }
output "dead_letter_path" { value = "${azurerm_servicebus_queue.webhooks.name}/$deadletterqueue" }
output "endpoint" { value = "sb://${azurerm_servicebus_namespace.this.name}.servicebus.windows.net/" }
