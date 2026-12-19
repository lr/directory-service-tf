locals {
  admin_username    = "Admin"
  admin_secret_name = coalesce(var.admin_secret_name, "${var.domain_name}/admin")
  base_dn           = join(",", [for label in split(".", var.domain_name) : "DC=${label}"])
}

# --- Admin credentials ---------------------------------------------------------
# AWS requires 8-64 characters drawn from at least three of: lowercase, uppercase,
# digits and symbols. The password is also stored in Terraform state, because the
# directory resource has no write-only password argument: use encrypted remote state.

resource "random_password" "admin" {
  length           = 32
  min_lower        = 2
  min_upper        = 2
  min_numeric      = 2
  min_special      = 2
  override_special = "!#%*+-=_"
}

resource "aws_secretsmanager_secret" "admin" {
  name                    = local.admin_secret_name
  description             = "Admin credentials for the ${var.domain_name} AWS Managed Microsoft AD directory"
  kms_key_id              = var.admin_secret_kms_key_id
  recovery_window_in_days = var.admin_secret_recovery_window_in_days
  tags                    = var.tags
}

resource "aws_secretsmanager_secret_version" "admin" {
  secret_id = aws_secretsmanager_secret.admin.id
  secret_string = jsonencode({
    username = local.admin_username
    password = random_password.admin.result
    domain   = var.domain_name
  })
}

# --- Directory -----------------------------------------------------------------

resource "aws_directory_service_directory" "this" {
  type        = "MicrosoftAD"
  edition     = var.edition
  name        = var.domain_name
  short_name  = var.short_name
  description = var.description
  password    = random_password.admin.result

  desired_number_of_domain_controllers = var.desired_number_of_domain_controllers
  enable_directory_data_access         = var.enable_directory_data_access

  vpc_settings {
    vpc_id     = var.vpc_id
    subnet_ids = var.subnet_ids
  }

  tags = var.tags

  lifecycle {
    # Changing the admin password here would replace the whole directory. Rotate it
    # in the directory instead (aws ds reset-user-password) and update the secret.
    ignore_changes = [password]
  }
}

# --- Security event logs -------------------------------------------------------

resource "aws_cloudwatch_log_group" "this" {
  count = var.enable_log_subscription ? 1 : 0

  # AWS Directory Service requires log groups under /aws/directoryservice/.
  name              = "/aws/directoryservice/${aws_directory_service_directory.this.id}"
  retention_in_days = var.log_retention_in_days
  tags              = var.tags
}

data "aws_iam_policy_document" "logs" {
  count = var.enable_log_subscription ? 1 : 0

  statement {
    effect    = "Allow"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.this[0].arn}:*"]

    principals {
      type        = "Service"
      identifiers = ["ds.amazonaws.com"]
    }
  }
}

resource "aws_cloudwatch_log_resource_policy" "this" {
  count = var.enable_log_subscription ? 1 : 0

  # Resource policies are account-wide, so the name includes the directory ID.
  policy_name     = "directoryservice-${aws_directory_service_directory.this.id}"
  policy_document = data.aws_iam_policy_document.logs[0].json
}

resource "aws_directory_service_log_subscription" "this" {
  count = var.enable_log_subscription ? 1 : 0

  directory_id   = aws_directory_service_directory.this.id
  log_group_name = aws_cloudwatch_log_group.this[0].name

  depends_on = [aws_cloudwatch_log_resource_policy.this]
}

# --- DNS -----------------------------------------------------------------------

resource "aws_vpc_dhcp_options" "this" {
  count = var.manage_vpc_dhcp_options ? 1 : 0

  domain_name         = var.domain_name
  domain_name_servers = aws_directory_service_directory.this.dns_ip_addresses
  tags                = merge(var.tags, { Name = var.domain_name })
}

resource "aws_vpc_dhcp_options_association" "this" {
  count = var.manage_vpc_dhcp_options ? 1 : 0

  vpc_id          = var.vpc_id
  dhcp_options_id = aws_vpc_dhcp_options.this[0].id
}

resource "aws_directory_service_conditional_forwarder" "this" {
  for_each = var.conditional_forwarders

  directory_id       = aws_directory_service_directory.this.id
  remote_domain_name = each.key
  dns_ips            = each.value
}
