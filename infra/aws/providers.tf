provider "aws" {
  region = var.region

  # Credenciales dummy SOLO con emulador; con nube real se usan las del entorno/perfil.
  access_key = var.use_emulator ? "test" : null
  secret_key = var.use_emulator ? "test" : null

  skip_credentials_validation = var.use_emulator
  skip_metadata_api_check     = var.use_emulator
  skip_requesting_account_id  = false
  s3_use_path_style           = var.use_emulator

  dynamic "endpoints" {
    for_each = var.use_emulator ? [1] : []
    content {
      ec2              = var.emulator_endpoint
      kms              = var.emulator_endpoint
      secretsmanager   = var.emulator_endpoint
      rds              = var.emulator_endpoint
      sqs              = var.emulator_endpoint
      s3               = var.emulator_endpoint
      cloudtrail       = var.emulator_endpoint
      iam              = var.emulator_endpoint
      ecs              = var.emulator_endpoint
      eks              = var.emulator_endpoint
      elbv2            = var.emulator_endpoint
      wafv2            = var.emulator_endpoint
      cloudwatchlogs   = var.emulator_endpoint
      acm              = var.emulator_endpoint
      sts              = var.emulator_endpoint
      servicediscovery = var.emulator_endpoint
    }
  }

  # paylab=true en todo recurso etiquetable (sirve para destruir el entorno)
  default_tags {
    tags = {
      paylab  = "true"
      project = var.project_name
      managed = "opentofu"
    }
  }
}
