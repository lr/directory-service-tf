variable "domain_name" {
  description = "Fully qualified DNS name of the directory, such as corp.example.com."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+$", var.domain_name))
    error_message = "domain_name must be a fully qualified DNS name, such as corp.example.com."
  }
}

variable "short_name" {
  description = "NetBIOS name of the directory, such as CORP. AWS derives one from domain_name when null."
  type        = string
  default     = null

  validation {
    condition     = var.short_name == null || can(regex("^[A-Za-z0-9][A-Za-z0-9-]{0,14}$", var.short_name))
    error_message = "short_name must be 1-15 letters, digits or hyphens, starting with a letter or digit."
  }
}

variable "description" {
  description = "Description of the directory."
  type        = string
  default     = "Canonical Identity person directory"
}

variable "edition" {
  description = "AWS Managed Microsoft AD edition. Standard suits most directories; Enterprise adds capacity and multi-region replication at several times the price."
  type        = string
  default     = "Standard"

  validation {
    condition     = contains(["Standard", "Enterprise"], var.edition)
    error_message = "edition must be Standard or Enterprise."
  }
}

variable "vpc_id" {
  description = "ID of the VPC the domain controllers are placed in."
  type        = string
}

variable "subnet_ids" {
  description = "Two subnet IDs, in two different Availability Zones, for the domain controllers."
  type        = list(string)

  validation {
    condition     = length(var.subnet_ids) == 2
    error_message = "subnet_ids must contain exactly two subnets, in different Availability Zones."
  }
}

variable "desired_number_of_domain_controllers" {
  description = "Number of domain controllers. Null keeps the AWS default of two."
  type        = number
  default     = null

  validation {
    condition     = var.desired_number_of_domain_controllers == null || try(var.desired_number_of_domain_controllers >= 2, false)
    error_message = "desired_number_of_domain_controllers must be at least 2."
  }
}

variable "enable_directory_data_access" {
  description = "Enable the AWS Directory Service Data API, which manages users and groups through AWS APIs."
  type        = bool
  default     = false
}

variable "admin_secret_name" {
  description = "Name of the Secrets Manager secret holding the Admin credentials. Defaults to \"<domain_name>/admin\"."
  type        = string
  default     = null
}

variable "admin_secret_recovery_window_in_days" {
  description = "Days Secrets Manager keeps the admin secret after deletion (0 deletes it immediately)."
  type        = number
  default     = 30
}

variable "admin_secret_kms_key_id" {
  description = "KMS key for the admin secret. Null uses the AWS managed key for Secrets Manager."
  type        = string
  default     = null
}

variable "enable_log_subscription" {
  description = "Forward domain controller security event logs to CloudWatch Logs."
  type        = bool
  default     = true
}

variable "log_retention_in_days" {
  description = "Retention for the directory's CloudWatch log group."
  type        = number
  default     = 90
}

variable "manage_vpc_dhcp_options" {
  description = "Point the VPC's DHCP options at the directory's DNS servers. This replaces the DHCP options for every instance in the VPC, so leave it off for shared VPCs."
  type        = bool
  default     = false
}

variable "conditional_forwarders" {
  description = "DNS conditional forwarders, as a map of remote domain name to the DNS server IPs for it."
  type        = map(list(string))
  default     = {}
}

variable "tags" {
  description = "Tags applied to every resource the module creates."
  type        = map(string)
  default     = {}
}
