# A self-contained AWS Managed Microsoft AD (Standard) in its own small VPC.
# The domain controllers need no internet access, so the VPC has only two private
# subnets. To reach LDAP from outside the VPC, set enable_ssm_host = true for a
# small host to port-forward through with SSM Session Manager (see ssm_host.tf),
# or add your own access path (VPN, peering).

terraform {
  required_version = ">= 1.4"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 6.0, < 7.0"
    }
  }
}

provider "aws" {
  region = var.region

  default_tags {
    tags = var.tags
  }
}

data "aws_availability_zones" "available" {
  state = "available"
}

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = { Name = "${var.domain_name}-directory" }
}

resource "aws_subnet" "directory" {
  count = 2

  vpc_id            = aws_vpc.this.id
  availability_zone = data.aws_availability_zones.available.names[count.index]
  cidr_block        = cidrsubnet(var.vpc_cidr, 8, count.index)

  tags = { Name = "${var.domain_name}-directory-${data.aws_availability_zones.available.names[count.index]}" }
}

module "directory" {
  source = "../../modules/directory"

  domain_name = var.domain_name
  short_name  = var.short_name
  edition     = "Standard"
  vpc_id      = aws_vpc.this.id
  subnet_ids  = aws_subnet.directory[*].id

  # This VPC exists only for the directory, so it is safe to point its DHCP options at it.
  manage_vpc_dhcp_options = true
}
