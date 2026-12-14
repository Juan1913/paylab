data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

locals {
  name       = var.project_name
  account_id = data.aws_caller_identity.current.account_id
  partition  = data.aws_partition.current.partition
  azs        = ["${var.region}a", "${var.region}b"]

  enable_waf               = coalesce(var.enable_waf, !var.use_emulator) && var.enable_alb
  enable_cloudtrail        = coalesce(var.enable_cloudtrail, !var.use_emulator)
  enable_nat               = coalesce(var.enable_nat, true)
  enable_vpc_endpoints     = coalesce(var.enable_vpc_endpoints, !var.use_emulator)
  enable_service_discovery = coalesce(var.enable_service_discovery, !var.use_emulator)
  use_eks                  = var.compute == "eks" && coalesce(var.enable_eks, true)
  use_ecs                  = var.compute == "ecs"
  cloudtrail_name          = "${local.name}-trail"
  app_port                 = 8080
  app_mgmt_port            = 8081
  app_internal_ports       = [8080, 9200, 9300]
}

module "network" {
  source               = "./modules/network"
  name                 = local.name
  region               = var.region
  vpc_cidr             = var.vpc_cidr
  azs                  = local.azs
  app_port             = local.app_port
  app_mgmt_port        = local.app_mgmt_port
  app_internal_ports   = local.app_internal_ports
  cde_ports            = var.cde_ports
  alb_ingress_cidrs    = var.alb_ingress_cidrs
  enable_nat           = local.enable_nat
  enable_vpc_endpoints = local.enable_vpc_endpoints
  enable_flow_logs     = var.enable_flow_logs
  flow_log_bucket_arn  = module.logging.logs_bucket_arn
}

module "logging" {
  source            = "./modules/logging"
  name              = local.name
  region            = var.region
  account_id        = local.account_id
  partition         = local.partition
  data_key_arn      = module.kms.data_key_arn
  retention_days    = var.log_retention_days
  enable_cloudtrail = local.enable_cloudtrail
  cloudtrail_name   = local.cloudtrail_name
}

module "kms" {
  source               = "./modules/kms"
  name                 = local.name
  region               = var.region
  account_id           = local.account_id
  partition            = local.partition
  vault_user_role_arns = [module.iam.core_task_role_arn]
  data_user_role_arns  = values(module.iam.task_role_arns)
  auditor_role_arn     = module.iam.auditor_role_arn
  cloudtrail_name      = local.cloudtrail_name
}

module "messaging" {
  source       = "./modules/messaging"
  name         = local.name
  data_key_arn = module.kms.data_key_arn
}

module "data" {
  source                = "./modules/data"
  name                  = local.name
  cde_subnet_ids        = module.network.cde_subnet_ids
  db_sg_id              = module.network.sg_db_id
  data_key_arn          = module.kms.data_key_arn
  instance_class        = var.db_instance_class
  engine_version        = var.db_engine_version
  multi_az              = var.db_multi_az
  db_username           = "paylab"
  db_name               = "paylab"
  backup_retention_days = 7
  deletion_protection   = var.db_deletion_protection
}

module "secrets" {
  source               = "./modules/secrets"
  name                 = local.name
  data_key_arn         = module.kms.data_key_arn
  merchants            = var.merchants
  db_host              = module.data.endpoint_address
  db_port              = module.data.port
  db_name              = module.data.db_name
  db_username          = module.data.db_username
  db_password          = module.data.db_password
  recovery_window_days = var.secret_recovery_window_days
}

module "iam" {
  source                     = "./modules/iam"
  name                       = local.name
  partition                  = local.partition
  account_id                 = local.account_id
  auditor_trusted_principals = var.auditor_trusted_principals
  auditor_external_id        = var.auditor_external_id
  vault_key_arn              = module.kms.vault_key_arn
  data_key_arn               = module.kms.data_key_arn
  secret_arns = {
    db        = module.secrets.db_secret_arn
    platform  = module.secrets.platform_secret_arn
    merchants = module.secrets.merchant_secret_arns
  }
  webhook_queue_arn = module.messaging.webhook_queue_arn
  webhook_dlq_arn   = module.messaging.webhook_dlq_arn
}

module "edge" {
  count              = var.enable_alb ? 1 : 0
  source             = "./modules/edge"
  name               = local.name
  vpc_id             = module.network.vpc_id
  public_subnet_ids  = module.network.public_subnet_ids
  sg_alb_id          = module.network.sg_alb_id
  internal           = var.alb_internal
  app_port           = local.app_port
  app_mgmt_port      = local.app_mgmt_port
  access_logs_bucket = module.logging.alb_logs_bucket_id
  enable_waf         = local.enable_waf
  rate_limit         = var.waf_rate_limit
  data_key_arn       = module.kms.data_key_arn
  log_retention_days = var.log_retention_days
  cert_hostname      = "${local.name}.lab.local"
}

module "compute_ecs" {
  count                    = local.use_ecs ? 1 : 0
  source                   = "./modules/compute_ecs"
  name                     = local.name
  region                   = var.region
  vpc_id                   = module.network.vpc_id
  app_subnet_ids           = module.network.app_subnet_ids
  cde_subnet_ids           = module.network.cde_subnet_ids
  sg_app_id                = module.network.sg_app_id
  sg_cde_id                = module.network.sg_cde_id
  execution_role_arn       = module.iam.ecs_execution_role_arn
  task_role_arns           = module.iam.task_role_arns
  data_key_arn             = module.kms.data_key_arn
  log_retention_days       = var.log_retention_days
  images                   = var.images
  desired_count            = var.service_desired_count
  target_group_arn         = var.enable_alb ? module.edge[0].target_group_arn : null
  enable_service_discovery = local.enable_service_discovery
  db_endpoint              = module.data.endpoint_address
  secret_arns = {
    db        = module.secrets.db_secret_arn
    platform  = module.secrets.platform_secret_arn
    merchants = module.secrets.merchant_secret_arns
  }
  vault_key_alias   = module.kms.vault_key_alias
  webhook_queue_url = module.messaging.webhook_queue_url
}

module "compute_eks" {
  count               = local.use_eks ? 1 : 0
  source              = "./modules/compute_eks"
  name                = local.name
  app_subnet_ids      = module.network.app_subnet_ids
  cde_subnet_ids      = module.network.cde_subnet_ids
  sg_app_id           = module.network.sg_app_id
  data_key_arn        = module.kms.data_key_arn
  log_retention_days  = var.log_retention_days
  kubernetes_version  = var.eks_kubernetes_version
  node_instance_types = var.eks_node_instance_types
  node_desired        = var.service_desired_count
  public_endpoint     = var.eks_public_endpoint
  public_access_cidrs = var.eks_public_access_cidrs
}
