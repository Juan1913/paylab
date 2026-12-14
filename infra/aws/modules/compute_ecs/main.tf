variable "name" { type = string }
variable "region" { type = string }
variable "vpc_id" { type = string }
variable "app_subnet_ids" { type = list(string) }
variable "cde_subnet_ids" { type = list(string) }
variable "sg_app_id" { type = string }
variable "sg_cde_id" { type = string }
variable "execution_role_arn" { type = string }
variable "task_role_arns" { type = map(string) }
variable "data_key_arn" { type = string }
variable "log_retention_days" { type = number }
variable "images" { type = map(string) }
variable "desired_count" { type = number }
variable "target_group_arn" {
  description = "Target group del ALB para core (null si no hay ALB)."
  type        = string
  default     = null
}
variable "enable_service_discovery" {
  description = "Cloud Map (DNS privado paylab.local) para que los servicios se encuentren por nombre. NO VERIFICADO en LocalStack."
  type        = bool
}
variable "db_endpoint" { type = string }
variable "secret_arns" {
  type = object({
    db        = string
    platform  = string
    merchants = list(string)
  })
}
variable "vault_key_alias" { type = string }
variable "webhook_queue_url" { type = string }

locals {
  ns = "${var.name}.local"
  # puerto, subred, SG, CPU/memoria Fargate (minimas razonables del laboratorio)
  services = {
    core        = { port = 8080, subnets = var.app_subnet_ids, sg = var.sg_app_id, cpu = 512, mem = 1024 }
    acquirer    = { port = 9100, subnets = var.cde_subnet_ids, sg = var.sg_cde_id, cpu = 256, mem = 512 }
    merchantsim = { port = 9200, subnets = var.app_subnet_ids, sg = var.sg_app_id, cpu = 256, mem = 512 }
    control     = { port = 9300, subnets = var.app_subnet_ids, sg = var.sg_app_id, cpu = 256, mem = 512 }
  }
  sd = var.enable_service_discovery
  env = {
    core = [
      { name = "DATABASE_URL", value = "jdbc:postgresql://${var.db_endpoint}:5432/paylab?sslmode=require" },
      { name = "ACQUIRER_URL", value = "http://acquirer.${local.ns}:9100" },
      { name = "PAYLAB_VAULT_KMS_KEY", value = var.vault_key_alias },
      { name = "WEBHOOK_QUEUE_URL", value = var.webhook_queue_url },
    ]
    acquirer    = []
    merchantsim = [{ name = "CORE_URL", value = "http://core.${local.ns}:8080" }]
    control = [
      { name = "CORE_ADMIN_URL", value = "http://core.${local.ns}:8080" },
      { name = "MERCHANTSIM_URL", value = "http://merchantsim.${local.ns}:9200" },
    ]
  }
  secrets = {
    core = [
      { name = "POSTGRES_USER", valueFrom = "${var.secret_arns.db}:username::" },
      { name = "POSTGRES_PASSWORD", valueFrom = "${var.secret_arns.db}:password::" },
      { name = "CHECKOUT_SECRET", valueFrom = "${var.secret_arns.platform}:checkout_secret::" },
      { name = "LAB_ADMIN_TOKEN", valueFrom = "${var.secret_arns.platform}:admin_token::" },
    ]
    acquirer    = []
    merchantsim = [for i, a in var.secret_arns.merchants : { name = "MERCHANT_${i + 1}_CREDENTIALS", valueFrom = a }]
    control = [
      { name = "LAB_CONTROL_TOKEN", valueFrom = "${var.secret_arns.platform}:control_token::" },
      { name = "LAB_ADMIN_TOKEN", valueFrom = "${var.secret_arns.platform}:admin_token::" },
    ]
  }
}

resource "aws_ecs_cluster" "this" {
  name = "${var.name}-cluster"
  setting {
    name  = "containerInsights"
    value = "enabled"
  }
}

resource "aws_ecs_cluster_capacity_providers" "this" {
  cluster_name       = aws_ecs_cluster.this.name
  capacity_providers = ["FARGATE"]
}

resource "aws_cloudwatch_log_group" "svc" {
  for_each          = local.services
  name              = "/${var.name}/ecs/${each.key}"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.data_key_arn
}

resource "aws_service_discovery_private_dns_namespace" "this" {
  count       = local.sd ? 1 : 0
  name        = local.ns
  description = "DNS privado de servicios PayLab"
  vpc         = var.vpc_id
}

resource "aws_service_discovery_service" "svc" {
  for_each = local.sd ? local.services : {}
  name     = each.key
  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.this[0].id
    routing_policy = "MULTIVALUE"
    dns_records {
      type = "A"
      ttl  = 10
    }
  }
  health_check_custom_config {}
}

resource "aws_ecs_task_definition" "svc" {
  for_each                 = local.services
  family                   = "${var.name}-${each.key}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = each.value.cpu
  memory                   = each.value.mem
  execution_role_arn       = var.execution_role_arn
  task_role_arn            = var.task_role_arns[each.key]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  # /tmp escribible porque el rootfs es de solo lectura (equivale al tmpfs del compose)
  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([{
    name                   = each.key
    image                  = var.images[each.key]
    essential              = true
    user                   = "10001:10001" # no root
    readonlyRootFilesystem = true
    privileged             = false
    portMappings           = [{ containerPort = each.value.port, protocol = "tcp" }]
    environment            = local.env[each.key]
    secrets                = local.secrets[each.key]
    mountPoints            = [{ sourceVolume = "tmp", containerPath = "/tmp", readOnly = false }]
    linuxParameters = {
      initProcessEnabled = true
      capabilities       = { drop = ["ALL"] }
    }
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        "awslogs-group"         = aws_cloudwatch_log_group.svc[each.key].name
        "awslogs-region"        = var.region
        "awslogs-stream-prefix" = each.key
      }
    }
  }])
}

resource "aws_ecs_service" "svc" {
  for_each                           = local.services
  name                               = each.key
  cluster                            = aws_ecs_cluster.this.id
  task_definition                    = aws_ecs_task_definition.svc[each.key].arn
  desired_count                      = var.desired_count
  launch_type                        = "FARGATE"
  platform_version                   = "LATEST"
  enable_execute_command             = false
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  propagate_tags                     = "SERVICE"

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = each.value.subnets
    security_groups  = [each.value.sg]
    assign_public_ip = false
  }

  dynamic "load_balancer" {
    for_each = each.key == "core" && var.target_group_arn != null ? [1] : []
    content {
      target_group_arn = var.target_group_arn
      container_name   = "core"
      container_port   = 8080
    }
  }

  dynamic "service_registries" {
    for_each = local.sd ? [1] : []
    content {
      registry_arn = aws_service_discovery_service.svc[each.key].arn
    }
  }

  depends_on = [aws_ecs_cluster_capacity_providers.this]
}

output "cluster_name" { value = aws_ecs_cluster.this.name }
output "cluster_arn" { value = aws_ecs_cluster.this.arn }
output "task_definition_arns" { value = { for k, t in aws_ecs_task_definition.svc : k => t.arn } }
output "service_names" { value = [for k, s in aws_ecs_service.svc : s.name] }
output "log_groups" { value = [for k, g in aws_cloudwatch_log_group.svc : g.name] }
