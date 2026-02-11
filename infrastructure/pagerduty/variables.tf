variable "team_name" {
  description = "The PagerDuty team, and the prefix of the schedules and policies"
  type        = string
  default     = "Booking Platform"
}

variable "on_call_engineers" {
  description = "E-mail addresses of the PagerDuty users in the weekly rotation, in rotation order"
  type        = list(string)

  validation {
    condition     = length(var.on_call_engineers) >= 2
    error_message = "A rotation with a primary and a secondary needs at least two people."
  }
}

variable "escalation_managers" {
  description = "E-mail addresses of the PagerDuty users paged when neither on-call engineer answers"
  type        = list(string)

  validation {
    condition     = length(var.escalation_managers) >= 1
    error_message = "Someone must be at the end of the escalation."
  }
}

variable "time_zone" {
  description = "Time zone of the rotations (IANA name)"
  type        = string
  default     = "UTC"
}

variable "rotation_start" {
  description = "When the first shift starts: the hand-over time every week after it (RFC 3339)"
  type        = string
  default     = "2026-02-09T10:00:00Z" # a Monday, 10:00
}
