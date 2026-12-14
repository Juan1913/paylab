variable "name" { type = string }
variable "app_subnet_ids" { type = list(string) }
variable "cde_subnet_ids" { type = list(string) }
variable "sg_app_id" { type = string }
variable "data_key_arn" { type = string }
variable "log_retention_days" { type = number }
variable "kubernetes_version" { type = string }
variable "node_instance_types" { type = list(string) }
variable "node_desired" { type = number }
variable "public_endpoint" {
  description = "API publica de EKS (false = solo privada, recomendado)."
  type        = bool
}
variable "public_access_cidrs" { type = list(string) }

data "aws_partition" "current" {}

resource "aws_iam_role" "cluster" {
  name = "${var.name}-eks-cluster"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Principal = { Service = "eks.amazonaws.com" }, Action = "sts:AssumeRole" }]
  })
}

resource "aws_iam_role_policy_attachment" "cluster" {
  role       = aws_iam_role.cluster.name
  policy_arn = "arn:${data.aws_partition.current.partition}:iam::aws:policy/AmazonEKSClusterPolicy"
}

resource "aws_iam_role" "node" {
  name = "${var.name}-eks-node"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Principal = { Service = "ec2.amazonaws.com" }, Action = "sts:AssumeRole" }]
  })
}

resource "aws_iam_role_policy_attachment" "node" {
  for_each = toset([
    "AmazonEKSWorkerNodePolicy",
    "AmazonEKS_CNI_Policy",
    "AmazonEC2ContainerRegistryReadOnly",
  ])
  role       = aws_iam_role.node.name
  policy_arn = "arn:${data.aws_partition.current.partition}:iam::aws:policy/${each.key}"
}

resource "aws_cloudwatch_log_group" "cluster" {
  name              = "/aws/eks/${var.name}-eks/cluster"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.data_key_arn
}

resource "aws_eks_cluster" "this" {
  name     = "${var.name}-eks"
  role_arn = aws_iam_role.cluster.arn
  version  = var.kubernetes_version

  enabled_cluster_log_types = ["api", "audit", "authenticator", "controllerManager", "scheduler"]

  vpc_config {
    subnet_ids              = concat(var.app_subnet_ids, var.cde_subnet_ids)
    security_group_ids      = [var.sg_app_id]
    endpoint_private_access = true
    endpoint_public_access  = var.public_endpoint
    public_access_cidrs     = var.public_endpoint ? var.public_access_cidrs : null
  }

  encryption_config {
    resources = ["secrets"]
    provider {
      key_arn = var.data_key_arn
    }
  }

  depends_on = [aws_iam_role_policy_attachment.cluster, aws_cloudwatch_log_group.cluster]
}

# Un node group en subredes app (los pods de la zona CDE se aislan con NetworkPolicy y taints, ver k8s/)
resource "aws_eks_node_group" "app" {
  cluster_name    = aws_eks_cluster.this.name
  node_group_name = "${var.name}-app"
  node_role_arn   = aws_iam_role.node.arn
  subnet_ids      = var.app_subnet_ids
  instance_types  = var.node_instance_types
  ami_type        = "AL2023_x86_64_STANDARD"
  capacity_type   = "ON_DEMAND"

  scaling_config {
    desired_size = var.node_desired
    min_size     = 1
    max_size     = var.node_desired + 1
  }

  update_config { max_unavailable = 1 }

  depends_on = [aws_iam_role_policy_attachment.node]
}

# Un node group dedicado en subredes CDE para cargas del titular de tarjeta
resource "aws_eks_node_group" "cde" {
  cluster_name    = aws_eks_cluster.this.name
  node_group_name = "${var.name}-cde"
  node_role_arn   = aws_iam_role.node.arn
  subnet_ids      = var.cde_subnet_ids
  instance_types  = var.node_instance_types
  ami_type        = "AL2023_x86_64_STANDARD"

  labels = { zone = "cde" }
  taint {
    key    = "zone"
    value  = "cde"
    effect = "NO_SCHEDULE"
  }

  scaling_config {
    desired_size = 1
    min_size     = 1
    max_size     = 2
  }

  depends_on = [aws_iam_role_policy_attachment.node]
}

output "cluster_name" { value = aws_eks_cluster.this.name }
output "cluster_endpoint" { value = aws_eks_cluster.this.endpoint }
output "node_groups" { value = [aws_eks_node_group.app.node_group_name, aws_eks_node_group.cde.node_group_name] }
