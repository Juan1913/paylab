variable "name" { type = string }
variable "vpc_cidr" { type = string }
variable "azs" { type = list(string) }
variable "app_port" { type = number }
variable "app_mgmt_port" { type = number }
variable "cde_ports" {
  description = "Puertos TCP que la zona CDE acepta desde la zona app (autorizador/adquirente simulado, base de datos)."
  type        = list(number)
}
variable "alb_ingress_cidrs" { type = list(string) }
variable "enable_nat" {
  description = "NAT gateway para la salida de la zona app (imprescindible: ECR/updates). La zona CDE nunca tiene ruta a internet."
  type        = bool
}
variable "enable_vpc_endpoints" {
  description = "Endpoints de VPC (S3 gateway; KMS, Secrets Manager, Logs, SQS, ECR interface) para que app/CDE no necesiten internet."
  type        = bool
}
variable "enable_flow_logs" { type = bool }
variable "flow_log_bucket_arn" { type = string }
variable "region" { type = string }
variable "app_internal_ports" {
  description = "Puertos entre servicios de la zona app (core 8080, merchantsim 9200, control 9300)."
  type        = list(number)
}
