output "directory_id" {
  value = module.directory.directory_id
}

output "domain_name" {
  value = module.directory.domain_name
}

output "base_dn" {
  value = module.directory.base_dn
}

output "delegated_ou_dn" {
  value = module.directory.delegated_ou_dn
}

output "dns_ip_addresses" {
  value = module.directory.dns_ip_addresses
}

output "security_group_id" {
  value = module.directory.security_group_id
}

output "admin_secret_arn" {
  value = module.directory.admin_secret_arn
}

output "vpc_id" {
  value = aws_vpc.this.id
}

output "ssm_host_instance_id" {
  description = "The SSM host's instance ID, or null when enable_ssm_host is false."
  value       = try(aws_instance.ssm_host[0].id, null)
}

output "ssm_port_forward_commands" {
  description = "Commands that forward one domain controller's KDC (88) and LDAP (389) to local ports 10088 and 10389. Each runs in its own terminal."
  value = var.enable_ssm_host ? {
    kdc  = "aws ssm start-session --region ${var.region} --target ${aws_instance.ssm_host[0].id} --document-name AWS-StartPortForwardingSessionToRemoteHost --parameters '{\"host\":[\"${local.ssm_target_dc}\"],\"portNumber\":[\"88\"],\"localPortNumber\":[\"10088\"]}'"
    ldap = "aws ssm start-session --region ${var.region} --target ${aws_instance.ssm_host[0].id} --document-name AWS-StartPortForwardingSessionToRemoteHost --parameters '{\"host\":[\"${local.ssm_target_dc}\"],\"portNumber\":[\"389\"],\"localPortNumber\":[\"10389\"]}'"
  } : null
}
