locals {
  az_count = length(var.azs)
  # /16 -> /24: [0..] publica, [10..] app, [20..] cde
  public_cidrs = [for i in range(local.az_count) : cidrsubnet(var.vpc_cidr, 8, i)]
  app_cidrs    = [for i in range(local.az_count) : cidrsubnet(var.vpc_cidr, 8, 10 + i)]
  cde_cidrs    = [for i in range(local.az_count) : cidrsubnet(var.vpc_cidr, 8, 20 + i)]
}

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = { Name = "${var.name}-vpc" }
}

# La SG por defecto queda sin reglas (CIS 5.4): nada la usa.
resource "aws_default_security_group" "default" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name}-default-deny" }
}

resource "aws_subnet" "public" {
  count                   = local.az_count
  vpc_id                  = aws_vpc.this.id
  cidr_block              = local.public_cidrs[count.index]
  availability_zone       = var.azs[count.index]
  map_public_ip_on_launch = false
  tags                    = { Name = "${var.name}-public-${count.index}", tier = "public" }
}

resource "aws_subnet" "app" {
  count             = local.az_count
  vpc_id            = aws_vpc.this.id
  cidr_block        = local.app_cidrs[count.index]
  availability_zone = var.azs[count.index]
  tags              = { Name = "${var.name}-app-${count.index}", tier = "app" }
}

resource "aws_subnet" "cde" {
  count             = local.az_count
  vpc_id            = aws_vpc.this.id
  cidr_block        = local.cde_cidrs[count.index]
  availability_zone = var.azs[count.index]
  tags              = { Name = "${var.name}-cde-${count.index}", tier = "cde" }
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name}-igw" }
}

resource "aws_eip" "nat" {
  count  = var.enable_nat ? 1 : 0
  domain = "vpc"
  tags   = { Name = "${var.name}-nat" }
}

resource "aws_nat_gateway" "this" {
  count         = var.enable_nat ? 1 : 0
  allocation_id = aws_eip.nat[0].id
  subnet_id     = aws_subnet.public[0].id
  tags          = { Name = "${var.name}-nat" }
  depends_on    = [aws_internet_gateway.this]
}

# --- Rutas ---
resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name}-rt-public" }
}

resource "aws_route" "public_inet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.this.id
}

resource "aws_route_table_association" "public" {
  count          = local.az_count
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

resource "aws_route_table" "app" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name}-rt-app" }
}

resource "aws_route" "app_nat" {
  count                  = var.enable_nat ? 1 : 0
  route_table_id         = aws_route_table.app.id
  destination_cidr_block = "0.0.0.0/0"
  nat_gateway_id         = aws_nat_gateway.this[0].id
}

resource "aws_route_table_association" "app" {
  count          = local.az_count
  subnet_id      = aws_subnet.app[count.index].id
  route_table_id = aws_route_table.app.id
}

# CDE: solo la ruta local (implicita). Sin ruta por defecto: no hay salida a internet.
resource "aws_route_table" "cde" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name}-rt-cde" }
}

resource "aws_route_table_association" "cde" {
  count          = local.az_count
  subnet_id      = aws_subnet.cde[count.index].id
  route_table_id = aws_route_table.cde.id
}

# --- Security groups (minimo privilegio, referenciadas entre si) ---
resource "aws_security_group" "alb" {
  name_prefix = "${var.name}-alb-"
  description = "ALB: HTTPS desde CIDRs permitidos"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-sg-alb" }
  lifecycle { create_before_destroy = true }
}

resource "aws_security_group" "app" {
  name_prefix = "${var.name}-app-"
  description = "Zona app: nucleo, simulador, control"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-sg-app" }
  lifecycle { create_before_destroy = true }
}

resource "aws_security_group" "cde" {
  name_prefix = "${var.name}-cde-"
  description = "Zona CDE: adquirente simulado y servicios del titular de tarjeta"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-sg-cde" }
  lifecycle { create_before_destroy = true }
}

resource "aws_security_group" "db" {
  name_prefix = "${var.name}-db-"
  description = "RDS PostgreSQL (subredes CDE)"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-sg-db" }
  lifecycle { create_before_destroy = true }
}

resource "aws_security_group" "vpce" {
  name_prefix = "${var.name}-vpce-"
  description = "Endpoints de VPC: 443 desde app y CDE"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-sg-vpce" }
  lifecycle { create_before_destroy = true }
}

resource "aws_vpc_security_group_ingress_rule" "alb_https" {
  for_each          = toset(var.alb_ingress_cidrs)
  security_group_id = aws_security_group.alb.id
  description       = "HTTPS cliente"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = each.value
}

resource "aws_vpc_security_group_egress_rule" "alb_to_app" {
  for_each                     = toset([tostring(var.app_port), tostring(var.app_mgmt_port)])
  security_group_id            = aws_security_group.alb.id
  description                  = "ALB hacia app (trafico y health check)"
  ip_protocol                  = "tcp"
  from_port                    = tonumber(each.value)
  to_port                      = tonumber(each.value)
  referenced_security_group_id = aws_security_group.app.id
}

resource "aws_vpc_security_group_ingress_rule" "app_from_alb" {
  for_each                     = toset([tostring(var.app_port), tostring(var.app_mgmt_port)])
  security_group_id            = aws_security_group.app.id
  description                  = "Desde ALB"
  ip_protocol                  = "tcp"
  from_port                    = tonumber(each.value)
  to_port                      = tonumber(each.value)
  referenced_security_group_id = aws_security_group.alb.id
}

resource "aws_vpc_security_group_egress_rule" "app_to_cde" {
  for_each                     = toset([for p in var.cde_ports : tostring(p)])
  security_group_id            = aws_security_group.app.id
  description                  = "App hacia CDE"
  ip_protocol                  = "tcp"
  from_port                    = tonumber(each.value)
  to_port                      = tonumber(each.value)
  referenced_security_group_id = aws_security_group.cde.id
}

resource "aws_vpc_security_group_egress_rule" "app_https_out" {
  security_group_id = aws_security_group.app.id
  description       = "Salida HTTPS (ECR, webhooks de comercios) via NAT; unica salida a internet"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = "0.0.0.0/0"
}

resource "aws_vpc_security_group_egress_rule" "app_to_db" {
  security_group_id            = aws_security_group.app.id
  description                  = "App hacia PostgreSQL"
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
  referenced_security_group_id = aws_security_group.db.id
}

# CDE solo acepta desde app, por puertos concretos
resource "aws_vpc_security_group_ingress_rule" "cde_from_app" {
  for_each                     = toset([for p in var.cde_ports : tostring(p)])
  security_group_id            = aws_security_group.cde.id
  description                  = "Solo desde app"
  ip_protocol                  = "tcp"
  from_port                    = tonumber(each.value)
  to_port                      = tonumber(each.value)
  referenced_security_group_id = aws_security_group.app.id
}

resource "aws_vpc_security_group_egress_rule" "cde_to_vpce" {
  security_group_id            = aws_security_group.cde.id
  description                  = "CDE solo habla con endpoints de VPC (KMS, Secrets, Logs)"
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  referenced_security_group_id = aws_security_group.vpce.id
}

resource "aws_vpc_security_group_egress_rule" "cde_to_db" {
  security_group_id            = aws_security_group.cde.id
  description                  = "CDE hacia PostgreSQL"
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
  referenced_security_group_id = aws_security_group.db.id
}

resource "aws_vpc_security_group_egress_rule" "app_to_vpce" {
  security_group_id            = aws_security_group.app.id
  description                  = "App hacia endpoints de VPC"
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  referenced_security_group_id = aws_security_group.vpce.id
}

resource "aws_vpc_security_group_ingress_rule" "db_from_app" {
  security_group_id            = aws_security_group.db.id
  description                  = "Desde app"
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
  referenced_security_group_id = aws_security_group.app.id
}

resource "aws_vpc_security_group_ingress_rule" "db_from_cde" {
  security_group_id            = aws_security_group.db.id
  description                  = "Desde CDE"
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
  referenced_security_group_id = aws_security_group.cde.id
}

resource "aws_vpc_security_group_ingress_rule" "vpce_from_app" {
  security_group_id            = aws_security_group.vpce.id
  description                  = "Desde app"
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  referenced_security_group_id = aws_security_group.app.id
}

resource "aws_vpc_security_group_ingress_rule" "vpce_from_cde" {
  security_group_id            = aws_security_group.vpce.id
  description                  = "Desde CDE"
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  referenced_security_group_id = aws_security_group.cde.id
}

# --- Endpoints de VPC ---
locals {
  interface_endpoints = var.enable_vpc_endpoints ? toset(["kms", "secretsmanager", "logs", "sqs", "ecr.api", "ecr.dkr"]) : toset([])
}

resource "aws_vpc_endpoint" "s3" {
  count             = var.enable_vpc_endpoints ? 1 : 0
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.app.id, aws_route_table.cde.id]
  tags              = { Name = "${var.name}-vpce-s3" }
}

resource "aws_vpc_endpoint" "interface" {
  for_each            = local.interface_endpoints
  vpc_id              = aws_vpc.this.id
  service_name        = "com.amazonaws.${var.region}.${each.key}"
  vpc_endpoint_type   = "Interface"
  subnet_ids          = aws_subnet.app[*].id
  security_group_ids  = [aws_security_group.vpce.id]
  private_dns_enabled = true
  tags                = { Name = "${var.name}-vpce-${each.key}" }
}

# --- NACLs (sin estado: se abren efimeros solo entre zonas necesarias) ---
locals {
  nacl_public = {
    in_https     = { dir = "ingress", n = 100, from = 443, to = 443, cidr = "0.0.0.0/0" }
    in_ephemeral = { dir = "ingress", n = 110, from = 1024, to = 65535, cidr = "0.0.0.0/0" }
    out_app      = { dir = "egress", n = 100, from = var.app_port, to = var.app_mgmt_port, cidr = var.vpc_cidr }
    out_eph      = { dir = "egress", n = 110, from = 1024, to = 65535, cidr = "0.0.0.0/0" }
    out_https    = { dir = "egress", n = 120, from = 443, to = 443, cidr = "0.0.0.0/0" }
  }
  nacl_app = merge(
    {
      in_alb       = { dir = "ingress", n = 100, from = var.app_port, to = var.app_mgmt_port, cidr = var.vpc_cidr }
      in_ephemeral = { dir = "ingress", n = 110, from = 1024, to = 65535, cidr = "0.0.0.0/0" }
      out_https    = { dir = "egress", n = 100, from = 443, to = 443, cidr = "0.0.0.0/0" }
      out_db       = { dir = "egress", n = 110, from = 5432, to = 5432, cidr = var.vpc_cidr }
      out_eph      = { dir = "egress", n = 120, from = 1024, to = 65535, cidr = var.vpc_cidr }
    },
    { for i, p in var.app_internal_ports : "in_int_${p}" => { dir = "ingress", n = 130 + i, from = p, to = p, cidr = var.vpc_cidr } },
    { for i, p in var.app_internal_ports : "out_int_${p}" => { dir = "egress", n = 140 + i, from = p, to = p, cidr = var.vpc_cidr } },
  )
}

resource "aws_network_acl" "public" {
  vpc_id     = aws_vpc.this.id
  subnet_ids = aws_subnet.public[*].id
  tags       = { Name = "${var.name}-nacl-public" }
}

resource "aws_network_acl_rule" "public" {
  for_each       = local.nacl_public
  network_acl_id = aws_network_acl.public.id
  rule_number    = each.value.n
  egress         = each.value.dir == "egress"
  protocol       = "tcp"
  rule_action    = "allow"
  cidr_block     = each.value.cidr
  from_port      = each.value.from
  to_port        = each.value.to
}

resource "aws_network_acl" "app" {
  vpc_id     = aws_vpc.this.id
  subnet_ids = aws_subnet.app[*].id
  tags       = { Name = "${var.name}-nacl-app" }
}

resource "aws_network_acl_rule" "app" {
  for_each       = local.nacl_app
  network_acl_id = aws_network_acl.app.id
  rule_number    = each.value.n
  egress         = each.value.dir == "egress"
  protocol       = "tcp"
  rule_action    = "allow"
  cidr_block     = each.value.cidr
  from_port      = each.value.from
  to_port        = each.value.to
}

# app -> cde, por subred CDE y puerto
locals {
  app_to_cde = {
    for pair in setproduct(range(local.az_count), var.cde_ports) :
    "${pair[0]}_${pair[1]}" => { idx = pair[0], port = pair[1] }
  }
}

resource "aws_network_acl_rule" "app_out_cde" {
  for_each       = local.app_to_cde
  network_acl_id = aws_network_acl.app.id
  rule_number    = 300 + index(keys(local.app_to_cde), each.key)
  egress         = true
  protocol       = "tcp"
  rule_action    = "allow"
  cidr_block     = local.cde_cidrs[each.value.idx]
  from_port      = each.value.port
  to_port        = each.value.port
}

resource "aws_network_acl" "cde" {
  vpc_id     = aws_vpc.this.id
  subnet_ids = aws_subnet.cde[*].id
  tags       = { Name = "${var.name}-nacl-cde" }
}

resource "aws_network_acl_rule" "cde_in_app" {
  for_each       = local.app_to_cde
  network_acl_id = aws_network_acl.cde.id
  rule_number    = 100 + index(keys(local.app_to_cde), each.key)
  egress         = false
  protocol       = "tcp"
  rule_action    = "allow"
  cidr_block     = local.app_cidrs[each.value.idx]
  from_port      = each.value.port
  to_port        = each.value.port
}

# Respuestas hacia app (efimeros) y llamadas de la CDE a endpoints/DB dentro de la VPC
resource "aws_network_acl_rule" "cde_out_eph" {
  network_acl_id = aws_network_acl.cde.id
  rule_number    = 100
  egress         = true
  protocol       = "tcp"
  rule_action    = "allow"
  cidr_block     = var.vpc_cidr
  from_port      = 1024
  to_port        = 65535
}

resource "aws_network_acl_rule" "cde_out_https" {
  network_acl_id = aws_network_acl.cde.id
  rule_number    = 110
  egress         = true
  protocol       = "tcp"
  rule_action    = "allow"
  cidr_block     = var.vpc_cidr
  from_port      = 443
  to_port        = 443
}

resource "aws_network_acl_rule" "cde_out_db" {
  network_acl_id = aws_network_acl.cde.id
  rule_number    = 120
  egress         = true
  protocol       = "tcp"
  rule_action    = "allow"
  cidr_block     = var.vpc_cidr
  from_port      = 5432
  to_port        = 5432
}

resource "aws_network_acl_rule" "cde_in_eph" {
  network_acl_id = aws_network_acl.cde.id
  rule_number    = 200
  egress         = false
  protocol       = "tcp"
  rule_action    = "allow"
  cidr_block     = var.vpc_cidr
  from_port      = 1024
  to_port        = 65535
}

# --- Flow logs hacia el bucket de logs ---
resource "aws_flow_log" "vpc" {
  count                    = var.enable_flow_logs ? 1 : 0
  vpc_id                   = aws_vpc.this.id
  traffic_type             = "ALL"
  log_destination_type     = "s3"
  log_destination          = "${var.flow_log_bucket_arn}/vpc-flow/"
  max_aggregation_interval = 60
  tags                     = { Name = "${var.name}-flowlog" }
}

# Trafico este-oeste dentro de la zona app, solo por los puertos de servicio
resource "aws_vpc_security_group_ingress_rule" "app_self" {
  for_each                     = toset([for p in var.app_internal_ports : tostring(p)])
  security_group_id            = aws_security_group.app.id
  description                  = "Entre servicios app"
  ip_protocol                  = "tcp"
  from_port                    = tonumber(each.value)
  to_port                      = tonumber(each.value)
  referenced_security_group_id = aws_security_group.app.id
}

resource "aws_vpc_security_group_egress_rule" "app_self" {
  for_each                     = toset([for p in var.app_internal_ports : tostring(p)])
  security_group_id            = aws_security_group.app.id
  description                  = "Entre servicios app"
  ip_protocol                  = "tcp"
  from_port                    = tonumber(each.value)
  to_port                      = tonumber(each.value)
  referenced_security_group_id = aws_security_group.app.id
}
