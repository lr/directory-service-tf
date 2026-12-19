# Optional: a tiny Linux host for reaching the directory from outside the VPC
# with SSM Session Manager port forwarding (enable_ssm_host = true).
#
# The host has no inbound rules at all. It gets a public IP only so the SSM agent
# can call out to Session Manager; its own subnet routes to an internet gateway,
# while the directory's subnets stay private. (VPC interface endpoints for ssm,
# ssmmessages and ec2messages avoid the public IP, at roughly $22/month more.)
#
# Forward the KDC (88) and LDAP (389) of a domain controller to your machine with
# the ssm_port_forward_commands output. SSM forwards TCP only, so set
# udp_preference_limit = 1 in krb5.conf to make Kerberos use TCP.

locals {
  ssm_host = var.enable_ssm_host ? 1 : 0
  # One domain controller is enough to test against.
  ssm_target_dc = try(sort(tolist(module.directory.dns_ip_addresses))[0], null)
}

resource "aws_internet_gateway" "ssm_host" {
  count = local.ssm_host

  vpc_id = aws_vpc.this.id

  tags = { Name = "${var.domain_name}-ssm-host" }
}

resource "aws_subnet" "ssm_host" {
  count = local.ssm_host

  vpc_id            = aws_vpc.this.id
  availability_zone = data.aws_availability_zones.available.names[0]
  cidr_block        = cidrsubnet(var.vpc_cidr, 8, 10)

  tags = { Name = "${var.domain_name}-ssm-host" }
}

resource "aws_route_table" "ssm_host" {
  count = local.ssm_host

  vpc_id = aws_vpc.this.id

  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.ssm_host[0].id
  }

  tags = { Name = "${var.domain_name}-ssm-host" }
}

resource "aws_route_table_association" "ssm_host" {
  count = local.ssm_host

  subnet_id      = aws_subnet.ssm_host[0].id
  route_table_id = aws_route_table.ssm_host[0].id
}

resource "aws_security_group" "ssm_host" {
  count = local.ssm_host

  name        = "${var.domain_name}-ssm-host"
  description = "SSM port-forwarding host: no inbound, all outbound"
  vpc_id      = aws_vpc.this.id

  egress {
    description = "Session Manager, package installs, and the domain controllers"
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }

  tags = { Name = "${var.domain_name}-ssm-host" }
}

data "aws_iam_policy_document" "ssm_host_assume" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "ssm_host" {
  count = local.ssm_host

  name_prefix        = "ssm-host-"
  assume_role_policy = data.aws_iam_policy_document.ssm_host_assume.json
}

resource "aws_iam_role_policy_attachment" "ssm_host" {
  count = local.ssm_host

  role       = aws_iam_role.ssm_host[0].name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_instance_profile" "ssm_host" {
  count = local.ssm_host

  name_prefix = "ssm-host-"
  role        = aws_iam_role.ssm_host[0].name
}

# The latest Amazon Linux 2023 for ARM (Graviton), which has the SSM agent.
data "aws_ssm_parameter" "al2023_arm64" {
  count = local.ssm_host

  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

resource "aws_instance" "ssm_host" {
  count = local.ssm_host

  ami                         = data.aws_ssm_parameter.al2023_arm64[0].insecure_value
  instance_type               = var.ssm_host_instance_type
  subnet_id                   = aws_subnet.ssm_host[0].id
  vpc_security_group_ids      = [aws_security_group.ssm_host[0].id]
  iam_instance_profile        = aws_iam_instance_profile.ssm_host[0].name
  associate_public_ip_address = true

  # Tools for checking the directory from inside the VPC: dig (bind-utils),
  # ldapsearch (openldap-clients) and kinit/klist (krb5-workstation).
  user_data = <<-EOF
    #!/bin/bash
    dnf install -y bind-utils openldap-clients krb5-workstation
  EOF

  metadata_options {
    http_tokens = "required"
  }

  root_block_device {
    encrypted   = true
    volume_type = "gp3"
  }

  # The AMI parameter moves with each release; don't replace the host for that.
  lifecycle {
    ignore_changes = [ami]
  }

  # The DHCP options point the VPC's DNS at the domain controllers, so the host
  # can look up the domain once they exist.
  depends_on = [module.directory, aws_route_table_association.ssm_host]

  tags = { Name = "${var.domain_name}-ssm-host" }
}
