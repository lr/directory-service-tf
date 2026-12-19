variable "region" {
  description = "AWS Region to deploy into."
  type        = string
  default     = "us-west-2"
}

variable "domain_name" {
  description = "Fully qualified DNS name of the directory, such as corp.example.com."
  type        = string
}

variable "short_name" {
  description = "NetBIOS name of the directory, such as CORP."
  type        = string
  default     = null
}

variable "vpc_cidr" {
  description = "CIDR block for the directory's VPC."
  type        = string
  default     = "10.20.0.0/16"
}

variable "tags" {
  description = "Tags applied to every resource through the provider's default_tags."
  type        = map(string)
  default     = { Project = "canonical-identity-directory" }
}

variable "enable_ssm_host" {
  description = "Create a small Linux host for SSM Session Manager port forwarding to the directory (see ssm_host.tf)."
  type        = bool
  default     = false
}

variable "ssm_host_instance_type" {
  description = "Instance type of the SSM host. Must be ARM (Graviton), as the host runs the arm64 Amazon Linux 2023 AMI. A t4g.nano (512 MB) is too small for dnf."
  type        = string
  default     = "t4g.micro"
}
