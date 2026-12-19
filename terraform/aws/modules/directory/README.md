# directory

Creates an AWS Managed Microsoft AD directory (Standard edition by default), with its
Admin credentials in Secrets Manager and, optionally, security event logs in CloudWatch,
VPC DHCP options pointing at the directory, and DNS conditional forwarders.

This module builds infrastructure only. Schema, OUs and directory entries are applied
separately (see the project README), using the outputs below.

## Usage

```hcl
module "directory" {
  source = "../../modules/directory"

  domain_name = "corp.example.com"
  short_name  = "CORP"
  vpc_id      = "vpc-0123456789abcdef0"
  subnet_ids  = ["subnet-aaaa", "subnet-bbbb"] # two Availability Zones
}
```

## Notes

- **Edition defaults to Standard**, unlike the AWS provider, which defaults to Enterprise.
- **The Admin password is in Terraform state.** It is generated and stored in Secrets
  Manager, but the directory resource has no write-only password argument, so it is also
  in state. Use encrypted remote state. Changes to the password are ignored after
  creation; rotate it in the directory and update the secret.
- **`manage_vpc_dhcp_options` replaces the VPC's DHCP options** for every instance in it.
  Leave it off for shared VPCs and configure DNS another way (DHCP options you already
  manage, or Route 53 Resolver).
- **Network access:** the directory gets its own security group (`security_group_id`).
  Add ingress rules there for the hosts that need LDAP (389) or LDAPS (636).
- **Transport security** (LDAPS, Kerberos) is the implementer's choice; see the project
  README.

## Inputs

| Name | Description | Default |
|---|---|---|
| `domain_name` | Fully qualified DNS name, such as `corp.example.com`. | required |
| `short_name` | NetBIOS name, such as `CORP`. | derived by AWS |
| `description` | Directory description. | `Canonical Identity person directory` |
| `edition` | `Standard` or `Enterprise`. | `Standard` |
| `vpc_id` | VPC for the domain controllers. | required |
| `subnet_ids` | Two subnets in different Availability Zones. | required |
| `desired_number_of_domain_controllers` | At least 2. | AWS default (2) |
| `enable_directory_data_access` | Enable the Directory Service Data API. | `false` |
| `admin_secret_name` | Secrets Manager secret name. | `<domain_name>/admin` |
| `admin_secret_recovery_window_in_days` | Recovery window for the secret. | `30` |
| `admin_secret_kms_key_id` | KMS key for the secret. | AWS managed key |
| `enable_log_subscription` | Send security logs to CloudWatch Logs. | `true` |
| `log_retention_in_days` | Log group retention. | `90` |
| `manage_vpc_dhcp_options` | Point the VPC's DHCP options at the directory. | `false` |
| `conditional_forwarders` | Map of remote domain to DNS server IPs. | `{}` |
| `tags` | Tags for all resources. | `{}` |

## Outputs

| Name | Description |
|---|---|
| `directory_id` | Directory ID, for example for `aws ds start-schema-extension`. |
| `domain_name` | DNS name of the directory. |
| `short_name` | NetBIOS name. |
| `base_dn` | LDAP base DN, such as `DC=corp,DC=example,DC=com`. |
| `delegated_ou_dn` | The OU AWS delegates to customers, named after the NetBIOS name. |
| `schema_dn` | Schema naming context DN, as used in schema extension LDIF. |
| `dns_ip_addresses` | DNS server (domain controller) IP addresses. |
| `security_group_id` | The directory's security group. |
| `admin_secret_arn` | Secret holding the Admin credentials (JSON: `username`, `password`, `domain`). |
| `log_group_name` | CloudWatch log group, or null when disabled. |
