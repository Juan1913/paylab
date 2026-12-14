variable "name" { type = string }
variable "vpc_id" { type = string }
variable "public_subnet_ids" { type = list(string) }
variable "sg_alb_id" { type = string }
variable "internal" { type = bool }
variable "app_port" { type = number }
variable "app_mgmt_port" { type = number }
variable "target_type" {
  description = "ip (ECS Fargate) o ip tambien para EKS con TargetGroupBinding."
  type        = string
  default     = "ip"
}
variable "access_logs_bucket" { type = string }
variable "enable_waf" { type = bool }
variable "rate_limit" {
  description = "Peticiones por IP en ventana de 5 min antes de bloquear."
  type        = number
}
variable "data_key_arn" { type = string }
variable "log_retention_days" { type = number }
variable "cert_hostname" { type = string }

# Certificado autofirmado SOLO de laboratorio (la clave privada queda en el estado de Terraform).
resource "tls_private_key" "lab" {
  algorithm = "RSA"
  rsa_bits  = 2048
}

resource "tls_self_signed_cert" "lab" {
  private_key_pem       = tls_private_key.lab.private_key_pem
  validity_period_hours = 8760
  dns_names             = [var.cert_hostname, "localhost"]
  allowed_uses          = ["key_encipherment", "digital_signature", "server_auth"]
  subject {
    common_name  = var.cert_hostname
    organization = "PayLab (laboratorio, no valido)"
  }
}

resource "aws_acm_certificate" "lab" {
  private_key      = tls_private_key.lab.private_key_pem
  certificate_body = tls_self_signed_cert.lab.cert_pem
  lifecycle { create_before_destroy = true }
}

resource "aws_lb" "this" {
  name                       = "${var.name}-alb"
  load_balancer_type         = "application"
  internal                   = var.internal
  security_groups            = [var.sg_alb_id]
  subnets                    = var.public_subnet_ids
  drop_invalid_header_fields = true
  enable_http2               = true
  enable_deletion_protection = false # laboratorio: debe poder destruirse
  idle_timeout               = 60

  access_logs {
    bucket  = var.access_logs_bucket
    prefix  = "alb"
    enabled = true
  }
}

resource "aws_lb_target_group" "core" {
  name        = "${var.name}-core"
  port        = var.app_port
  protocol    = "HTTP"
  target_type = var.target_type
  vpc_id      = var.vpc_id

  health_check {
    enabled             = true
    port                = tostring(var.app_mgmt_port)
    path                = "/actuator/health/readiness"
    matcher             = "200"
    interval            = 15
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }
}

# Solo HTTPS: no hay listener en el 80.
resource "aws_lb_listener" "https" {
  load_balancer_arn = aws_lb.this.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = aws_acm_certificate.lab.arn

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.core.arn
  }
}

# --- WAF (no soportado en emulador salvo plan Ultimate: ver enable_waf) ---
resource "aws_wafv2_web_acl" "this" {
  count       = var.enable_waf ? 1 : 0
  name        = "${var.name}-waf"
  description = "Reglas gestionadas basicas + rate limit"
  scope       = "REGIONAL"

  default_action {
    allow {}
  }

  rule {
    name     = "rate-limit-por-ip"
    priority = 1
    action {
      block {}
    }
    statement {
      rate_based_statement {
        limit              = var.rate_limit
        aggregate_key_type = "IP"
      }
    }
    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "${var.name}-rate-limit"
      sampled_requests_enabled   = true
    }
  }

  dynamic "rule" {
    for_each = {
      "AWSManagedRulesCommonRuleSet"          = 10
      "AWSManagedRulesKnownBadInputsRuleSet"  = 20
      "AWSManagedRulesAmazonIpReputationList" = 30
      "AWSManagedRulesSQLiRuleSet"            = 40
    }
    content {
      name     = rule.key
      priority = rule.value
      override_action {
        none {}
      }
      statement {
        managed_rule_group_statement {
          name        = rule.key
          vendor_name = "AWS"
        }
      }
      visibility_config {
        cloudwatch_metrics_enabled = true
        metric_name                = "${var.name}-${rule.key}"
        sampled_requests_enabled   = true
      }
    }
  }

  visibility_config {
    cloudwatch_metrics_enabled = true
    metric_name                = "${var.name}-waf"
    sampled_requests_enabled   = true
  }
}

resource "aws_wafv2_web_acl_association" "alb" {
  count        = var.enable_waf ? 1 : 0
  resource_arn = aws_lb.this.arn
  web_acl_arn  = aws_wafv2_web_acl.this[0].arn
}

resource "aws_cloudwatch_log_group" "waf" {
  count             = var.enable_waf ? 1 : 0
  name              = "aws-waf-logs-${var.name}"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.data_key_arn
}

resource "aws_wafv2_web_acl_logging_configuration" "this" {
  count                   = var.enable_waf ? 1 : 0
  resource_arn            = aws_wafv2_web_acl.this[0].arn
  log_destination_configs = [aws_cloudwatch_log_group.waf[0].arn]
}

output "alb_arn" { value = aws_lb.this.arn }
output "alb_dns_name" { value = aws_lb.this.dns_name }
output "target_group_arn" { value = aws_lb_target_group.core.arn }
output "https_listener_arn" { value = aws_lb_listener.https.arn }
output "web_acl_arn" { value = var.enable_waf ? aws_wafv2_web_acl.this[0].arn : null }
output "certificate_arn" { value = aws_acm_certificate.lab.arn }
