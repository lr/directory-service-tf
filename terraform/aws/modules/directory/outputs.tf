output "directory_id" {
  description = "ID of the directory, for example to pass to aws ds start-schema-extension."
  value       = aws_directory_service_directory.this.id
}

output "domain_name" {
  description = "Fully qualified DNS name of the directory."
  value       = aws_directory_service_directory.this.name
}

output "short_name" {
  description = "NetBIOS name of the directory."
  value       = aws_directory_service_directory.this.short_name
}

output "base_dn" {
  description = "LDAP base DN of the domain, such as DC=corp,DC=example,DC=com."
  value       = local.base_dn
}

output "delegated_ou_dn" {
  description = "The OU AWS delegates to customers, named after the NetBIOS name. Directory objects are created under it."
  value       = "OU=${aws_directory_service_directory.this.short_name},${local.base_dn}"
}

output "schema_dn" {
  description = "DN of the schema naming context, as used in schema extension LDIF."
  value       = "CN=Schema,CN=Configuration,${local.base_dn}"
}

output "dns_ip_addresses" {
  description = "IP addresses of the directory's DNS servers, which are also its domain controllers."
  value       = aws_directory_service_directory.this.dns_ip_addresses
}

output "security_group_id" {
  description = "ID of the security group AWS created for the domain controllers. Add ingress rules here to reach LDAP (389) or LDAPS (636)."
  value       = aws_directory_service_directory.this.security_group_id
}

output "admin_secret_arn" {
  description = "ARN of the Secrets Manager secret with the Admin credentials (JSON: username, password, domain)."
  value       = aws_secretsmanager_secret.admin.arn
}

output "log_group_name" {
  description = "CloudWatch log group receiving domain controller security logs, or null when disabled."
  value       = try(aws_cloudwatch_log_group.this[0].name, null)
}
