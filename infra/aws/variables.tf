variable "compute" {
  description = "Modo de computo: ecs (Fargate) o eks."
  type        = string
  default     = "ecs"
  validation {
    condition     = contains(["ecs", "eks"], var.compute)
    error_message = "compute debe ser \"ecs\" o \"eks\"."
  }
}

variable "region" {
  type    = string
  default = "us-east-1"
}

variable "project_name" {
  type    = string
  default = "paylab"
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,20}$", var.project_name))
    error_message = "project_name: minusculas, digitos y guiones (2-21 caracteres)."
  }
}

variable "use_emulator" {
  description = "true = provider apuntando a LocalStack con credenciales dummy."
  type        = bool
  default     = false
}

variable "emulator_endpoint" {
  type    = string
  default = "http://localstack-aws:4566"
}

# --- Recursos con soporte limitado en el emulador. null = decidir segun use_emulator ---
variable "enable_waf" {
  description = "WAFv2: en LocalStack requiere plan Ultimate (ver README). null => !use_emulator."
  type        = bool
  default     = null
}

variable "enable_eks" {
  description = "Solo aplica con compute=eks. EKS en LocalStack requiere plan Ultimate. null => true con compute=eks (se respeta compute)."
  type        = bool
  default     = null
}

variable "enable_cloudtrail" {
  description = "CloudTrail: en LocalStack requiere plan Ultimate. null => !use_emulator."
  type        = bool
  default     = null
}

variable "enable_nat" {
  description = "NAT gateway para la salida de la zona app. null => true."
  type        = bool
  default     = null
}

variable "enable_vpc_endpoints" {
  description = "Endpoints de VPC. null => !use_emulator (soporte de endpoints de interfaz en emulador NO VERIFICADO)."
  type        = bool
  default     = null
}

variable "enable_flow_logs" {
  type    = bool
  default = true
}

variable "enable_alb" {
  description = "ALB + certificado + WAF. ELBv2 requiere plan Base en LocalStack."
  type        = bool
  default     = true
}

variable "enable_service_discovery" {
  description = "Cloud Map para ECS. null => !use_emulator (servicediscovery en LocalStack NO VERIFICADO)."
  type        = bool
  default     = null
}

# --- Red ---
variable "vpc_cidr" {
  type    = string
  default = "10.20.0.0/16"
}

variable "alb_internal" {
  description = "true = ALB interno (por defecto); false = publico."
  type        = bool
  default     = true
}

variable "alb_ingress_cidrs" {
  description = "CIDRs que pueden llegar al ALB por 443."
  type        = list(string)
  default     = ["10.20.0.0/16"]
}

variable "cde_ports" {
  description = "Puertos que la zona CDE acepta desde app: 9100 adquirente simulado."
  type        = list(number)
  default     = [9100]
}

# --- Servicios ---
variable "merchants" {
  type    = list(string)
  default = ["demo1", "demo2"]
}

variable "images" {
  description = "Imagenes de aplicacion (las mismas de docker-compose). En nube real: URI de ECR."
  type        = map(string)
  default = {
    core        = "paylab-core:dev"
    acquirer    = "paylab-acquirer:dev"
    merchantsim = "paylab-merchantsim:dev"
    control     = "paylab-control:dev"
  }
}

variable "service_desired_count" {
  type    = number
  default = 1
}

variable "db_instance_class" {
  type    = string
  default = "db.t4g.micro"
}

variable "db_engine_version" {
  type    = string
  default = "16"
}

variable "db_multi_az" {
  type    = bool
  default = false
}

variable "db_deletion_protection" {
  description = "false en laboratorio para poder destruir. Poner true en una cuenta real."
  type        = bool
  default     = false
}

variable "log_retention_days" {
  description = "Retencion de logs (PCI DSS 10.5.1: 12 meses, 3 inmediatos)."
  type        = number
  default     = 365
}

variable "waf_rate_limit" {
  type    = number
  default = 1000
}

variable "auditor_trusted_principals" {
  description = "ARNs que pueden asumir el rol auditor (p. ej. el usuario/rol desde el que corre Prowler). Vacio = cuenta."
  type        = list(string)
  default     = []
}

variable "auditor_external_id" {
  type    = string
  default = "paylab-audit"
}

variable "eks_kubernetes_version" {
  type    = string
  default = "1.31"
}

variable "eks_node_instance_types" {
  type    = list(string)
  default = ["t3.medium"]
}

variable "eks_public_endpoint" {
  type    = bool
  default = false
}

variable "eks_public_access_cidrs" {
  type    = list(string)
  default = []
}

variable "secret_recovery_window_days" {
  type    = number
  default = 0
}
