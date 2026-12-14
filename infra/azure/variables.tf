variable "compute" {
  description = "Modo de computo: container_apps o aks."
  type        = string
  default     = "container_apps"
  validation {
    condition     = contains(["container_apps", "aks"], var.compute)
    error_message = "compute debe ser \"container_apps\" o \"aks\"."
  }
}

variable "region" {
  description = "Region de Azure (location)."
  type        = string
  default     = "eastus"
}

variable "project_name" {
  type    = string
  default = "paylab"
  validation {
    condition     = can(regex("^[a-z][a-z0-9]{1,14}$", var.project_name))
    error_message = "project_name: minusculas y digitos (2-15), sin guiones (se usa en nombres de storage/ACR)."
  }
}

variable "use_emulator" {
  type    = bool
  default = false
}

variable "emulator_endpoint" {
  description = "host:puerto del emulador para metadata_host (sin esquema). El compose lo publica con el alias localhost.localstack.cloud en la red mgmt."
  type        = string
  default     = "localhost.localstack.cloud:4566"
}

variable "subscription_id" {
  description = "Suscripcion de Azure. Con emulador basta el valor de relleno."
  type        = string
  default     = "00000000-0000-0000-0000-000000000000"
}

variable "tenant_id" {
  type    = string
  default = "00000000-0000-0000-0000-000000000000"
}

# --- Recursos con soporte limitado en el emulador. null = decidir segun use_emulator ---
variable "enable_app_gateway" {
  description = "Application Gateway WAF_v2. LocalStack for Azure documenta NO implementado Application Gateway clasico (solo App Gateway for Containers). null => !use_emulator."
  type        = bool
  default     = null
}

variable "enable_aks" {
  description = "Solo con compute=aks. AKS esta documentado en LocalStack (k3d). Por defecto true cuando compute=aks."
  type        = bool
  default     = null
}

variable "enable_flow_logs" {
  description = "VNet flow logs (Network Watcher). Documentado como NO implementado en LocalStack. null => !use_emulator."
  type        = bool
  default     = null
}

variable "enable_activity_log" {
  description = "Diagnostic setting de suscripcion (Activity Log). Soporte en emulador NO VERIFICADO. null => !use_emulator."
  type        = bool
  default     = null
}

variable "enable_acr" {
  description = "Azure Container Registry para las imagenes. Soporte en emulador NO VERIFICADO. null => !use_emulator."
  type        = bool
  default     = null
}

variable "enable_nat" {
  description = "NAT Gateway para la salida de la zona app (la CDE no tiene salida). Soporte NO VERIFICADO en emulador. null => !use_emulator."
  type        = bool
  default     = null
}

variable "enable_private_dns" {
  description = "Zona DNS privada para PostgreSQL con acceso privado. NO VERIFICADO en emulador. null => !use_emulator."
  type        = bool
  default     = null
}

variable "vnet_cidr" {
  type    = string
  default = "10.30.0.0/16"
}

variable "app_gateway_ingress_cidrs" {
  description = "Origenes permitidos hacia el Application Gateway (443)."
  type        = list(string)
  default     = ["10.30.0.0/16"]
}

variable "app_gateway_public" {
  description = "Application Gateway v2 requiere IP publica de frontend; el NSG limita quien llega."
  type        = bool
  default     = true
}

variable "cde_ports" {
  description = "Puertos que la zona CDE acepta desde app (9100 = adquirente simulado)."
  type        = list(number)
  default     = [9100]
}

variable "admin_ip_cidrs" {
  description = "IPs del operador permitidas en Key Vault/Storage (necesario para que OpenTofu cree secretos con red restringida)."
  type        = list(string)
  default     = []
}

variable "merchants" {
  type    = list(string)
  default = ["demo1", "demo2"]
}

variable "images" {
  type = map(string)
  default = {
    core        = "paylab-core:dev"
    acquirer    = "paylab-acquirer:dev"
    merchantsim = "paylab-merchantsim:dev"
    control     = "paylab-control:dev"
  }
}

variable "log_retention_days" {
  description = "Retencion de logs (PCI DSS 10.5.1: 12 meses)."
  type        = number
  default     = 365
}

variable "pg_sku_name" {
  type    = string
  default = "B_Standard_B1ms"
}

variable "servicebus_sku" {
  description = "Standard por coste. Premium es necesario para reglas de red y endpoints privados."
  type        = string
  default     = "Standard"
}

variable "secret_expiration_date" {
  description = "Caducidad de secretos y llaves (RFC3339)."
  type        = string
  default     = "2028-01-01T00:00:00Z"
}

variable "auditor_principal_ids" {
  description = "Object IDs (usuario/SP/identidad de tu escaner) que reciben Reader + Security Reader a nivel de suscripcion."
  type        = list(string)
  default     = []
}

variable "aks_kubernetes_version" {
  description = "null = ultima version por defecto del servicio."
  type        = string
  default     = null
}

variable "aks_private_cluster" {
  type    = bool
  default = true
}

variable "aks_node_vm_size" {
  type    = string
  default = "Standard_D2s_v5"
}

variable "aks_ingress_ip_index" {
  description = "Host dentro de la subred app para el Service interno de core (annotation azure-load-balancer-ipv4) usado como backend del Application Gateway."
  type        = number
  default     = 100
}
