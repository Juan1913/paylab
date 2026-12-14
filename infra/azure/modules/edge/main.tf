variable "name" { type = string }
variable "location" { type = string }
variable "resource_group_name" { type = string }
variable "tags" { type = map(string) }
variable "subnet_id" { type = string }
variable "identity_id" { type = string }
variable "cert_secret_id" { type = string }
variable "backend_ips" { type = list(string) }
variable "backend_host_name" {
  description = "Cabecera Host hacia el backend (FQDN de la app en Container Apps). null = IP/host del pool."
  type        = string
  default     = null
}
variable "backend_protocol" { type = string }
variable "backend_port" { type = number }
variable "probe_path" { type = string }
variable "probe_port" {
  type    = number
  default = null
}
variable "rate_limit_per_min" { type = number }

locals {
  n = var.name
}

resource "azurerm_public_ip" "gw" {
  name                = "${local.n}-agw-ip"
  location            = var.location
  resource_group_name = var.resource_group_name
  allocation_method   = "Static"
  sku                 = "Standard"
  zones               = ["1", "2", "3"]
  tags                = var.tags
}

resource "azurerm_web_application_firewall_policy" "this" {
  name                = "${local.n}-waf-policy"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags

  policy_settings {
    enabled                     = true
    mode                        = "Prevention"
    request_body_check          = true
    file_upload_limit_in_mb     = 10
    max_request_body_size_in_kb = 128
  }

  managed_rules {
    managed_rule_set {
      type    = "OWASP"
      version = "3.2"
    }
    managed_rule_set {
      type    = "Microsoft_BotManagerRuleSet"
      version = "1.0"
    }
  }

  custom_rules {
    name                 = "RateLimitPorIP"
    priority             = 10
    rule_type            = "RateLimitRule"
    action               = "Block"
    rate_limit_duration  = "OneMin"
    rate_limit_threshold = var.rate_limit_per_min
    group_rate_limit_by  = "ClientAddr"

    match_conditions {
      operator           = "IPMatch"
      negation_condition = true
      match_variables {
        variable_name = "RemoteAddr"
      }
      match_values = ["255.255.255.255/32"]
    }
  }
}

resource "azurerm_application_gateway" "this" {
  name                = "${local.n}-agw"
  location            = var.location
  resource_group_name = var.resource_group_name
  zones               = ["1", "2", "3"]
  firewall_policy_id  = azurerm_web_application_firewall_policy.this.id
  http2_enabled       = true
  tags                = var.tags

  sku {
    name = "WAF_v2"
    tier = "WAF_v2"
  }

  autoscale_configuration {
    min_capacity = 1
    max_capacity = 2
  }

  identity {
    type         = "UserAssigned"
    identity_ids = [var.identity_id]
  }

  ssl_policy {
    policy_type = "Predefined"
    policy_name = "AppGwSslPolicy20220101S" # TLS 1.2+ con suites fuertes
  }

  gateway_ip_configuration {
    name      = "gw-ip"
    subnet_id = var.subnet_id
  }

  frontend_port {
    name = "https"
    port = 443
  }

  frontend_ip_configuration {
    name                 = "public"
    public_ip_address_id = azurerm_public_ip.gw.id
  }

  ssl_certificate {
    name                = "lab-cert"
    key_vault_secret_id = var.cert_secret_id
  }

  backend_address_pool {
    name         = "core"
    ip_addresses = var.backend_ips
  }

  probe {
    name                                      = "core"
    protocol                                  = var.backend_protocol
    path                                      = var.probe_path
    port                                      = var.probe_port
    host                                      = var.backend_host_name
    pick_host_name_from_backend_http_settings = var.backend_host_name == null
    interval                                  = 15
    timeout                                   = 10
    unhealthy_threshold                       = 3
    match {
      status_code = ["200-499"]
    }
  }

  backend_http_settings {
    name                  = "core"
    protocol              = var.backend_protocol
    port                  = var.backend_port
    cookie_based_affinity = "Disabled"
    request_timeout       = 30
    host_name             = var.backend_host_name
    probe_name            = "core"
  }

  http_listener {
    name                           = "https"
    frontend_ip_configuration_name = "public"
    frontend_port_name             = "https"
    protocol                       = "Https"
    ssl_certificate_name           = "lab-cert"
  }

  request_routing_rule {
    name                       = "core"
    rule_type                  = "Basic"
    priority                   = 100
    http_listener_name         = "https"
    backend_address_pool_name  = "core"
    backend_http_settings_name = "core"
  }
}

output "id" { value = azurerm_application_gateway.this.id }
output "public_ip" { value = azurerm_public_ip.gw.ip_address }
output "waf_policy_id" { value = azurerm_web_application_firewall_policy.this.id }
