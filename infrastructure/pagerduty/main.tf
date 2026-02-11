# PagerDuty for the booking platform: who is on call, how a page escalates, and the two services
# Alertmanager sends to (docs/alerting.md).
#
#   export PAGERDUTY_TOKEN=<a REST API key with write access>
#   terraform init && terraform apply -var-file=team.tfvars
#   terraform output -raw p0_routing_key   # -> secret alertmanager-receivers, key pagerduty-p0-routing-key
#   terraform output -raw p1_routing_key   # -> key pagerduty-p1-routing-key
#
# State holds the routing keys: keep it in a remote backend with encryption (see backend.tf.example).

terraform {
  required_version = ">= 1.5"
  required_providers {
    pagerduty = {
      source  = "PagerDuty/pagerduty"
      version = "~> 3.15"
    }
  }
}

provider "pagerduty" {
  # The token comes from PAGERDUTY_TOKEN
}

# --------------------------------------------------------------------------------------------------
# People

data "pagerduty_user" "engineers" {
  for_each = toset(var.on_call_engineers)
  email    = each.value
}

data "pagerduty_user" "managers" {
  for_each = toset(var.escalation_managers)
  email    = each.value
}

resource "pagerduty_team" "booking" {
  name        = var.team_name
  description = "Owns the booking and payment platform"
}

resource "pagerduty_team_membership" "engineers" {
  for_each = data.pagerduty_user.engineers
  team_id  = pagerduty_team.booking.id
  user_id  = each.value.id
  role     = "responder"
}

locals {
  engineer_ids = [for email in var.on_call_engineers : data.pagerduty_user.engineers[email].id]
  # The secondary rotation is the primary one shifted by one person: nobody is both at once
  secondary_ids = concat(slice(local.engineer_ids, 1, length(local.engineer_ids)), [local.engineer_ids[0]])
}

# --------------------------------------------------------------------------------------------------
# On-call rotations: a week each, handed over on Monday morning
# pagerduty_schedule (API v1) is deprecated in favour of pagerduty_schedulev2, which wants every
# rotation's effective_since in the future at each apply: a fixed configuration could not be applied
# twice. v1 works for the whole 3.x provider line pinned above; move when v2 accepts a past start.

resource "pagerduty_schedule" "primary" {
  name      = "${var.team_name} - primary"
  time_zone = var.time_zone
  teams     = [pagerduty_team.booking.id]

  layer {
    name                         = "Weekly"
    start                        = var.rotation_start
    rotation_virtual_start       = var.rotation_start
    rotation_turn_length_seconds = 7 * 24 * 3600
    users                        = local.engineer_ids
  }
}

resource "pagerduty_schedule" "secondary" {
  name      = "${var.team_name} - secondary"
  time_zone = var.time_zone
  teams     = [pagerduty_team.booking.id]

  layer {
    name                         = "Weekly"
    start                        = var.rotation_start
    rotation_virtual_start       = var.rotation_start
    rotation_turn_length_seconds = 7 * 24 * 3600
    users                        = local.secondary_ids
  }
}

# --------------------------------------------------------------------------------------------------
# Escalation. P0: the primary has 5 minutes to acknowledge, then the secondary 10, then the
# managers. P1: 15 minutes each. Both repeat the chain twice before giving up.

resource "pagerduty_escalation_policy" "p0" {
  name      = "${var.team_name} - P0 (immediate)"
  num_loops = 2
  teams     = [pagerduty_team.booking.id]

  rule {
    escalation_delay_in_minutes = 5
    target {
      type = "schedule_reference"
      id   = pagerduty_schedule.primary.id
    }
  }
  rule {
    escalation_delay_in_minutes = 10
    target {
      type = "schedule_reference"
      id   = pagerduty_schedule.secondary.id
    }
  }
  rule {
    escalation_delay_in_minutes = 15
    dynamic "target" {
      for_each = data.pagerduty_user.managers
      content {
        type = "user_reference"
        id   = target.value.id
      }
    }
  }
}

resource "pagerduty_escalation_policy" "p1" {
  name      = "${var.team_name} - P1 (15 minutes)"
  num_loops = 2
  teams     = [pagerduty_team.booking.id]

  rule {
    escalation_delay_in_minutes = 15
    target {
      type = "schedule_reference"
      id   = pagerduty_schedule.primary.id
    }
  }
  rule {
    escalation_delay_in_minutes = 15
    target {
      type = "schedule_reference"
      id   = pagerduty_schedule.secondary.id
    }
  }
  rule {
    escalation_delay_in_minutes = 30
    dynamic "target" {
      for_each = data.pagerduty_user.managers
      content {
        type = "user_reference"
        id   = target.value.id
      }
    }
  }
}

# --------------------------------------------------------------------------------------------------
# Services: one per priority, so each has its own escalation and urgency

resource "pagerduty_service" "p0" {
  name                    = "Booking Platform - P0"
  description             = "Customers cannot book or pay, or money is wrong. Acknowledge within 5 minutes."
  escalation_policy       = pagerduty_escalation_policy.p0.id
  alert_creation          = "create_alerts_and_incidents"
  acknowledgement_timeout = 1800 # an acknowledged page that is not resolved pages again after 30 min
  auto_resolve_timeout    = "null"

  incident_urgency_rule {
    type    = "constant"
    urgency = "high"
  }

  auto_pause_notifications_parameters {
    enabled = false
  }
}

resource "pagerduty_service" "p1" {
  name                    = "Booking Platform - P1"
  description             = "Degraded: customers feel it or soon will. Respond within 15 minutes."
  escalation_policy       = pagerduty_escalation_policy.p1.id
  alert_creation          = "create_alerts_and_incidents"
  acknowledgement_timeout = 3600
  auto_resolve_timeout    = "null"

  incident_urgency_rule {
    type    = "constant"
    urgency = "high"
  }

  # A P1 that resolves itself within 5 minutes (a flapping alert) pages nobody
  auto_pause_notifications_parameters {
    enabled = true
    timeout = 300
  }
}

data "pagerduty_vendor" "prometheus" {
  name = "Prometheus"
}

resource "pagerduty_service_integration" "p0_alertmanager" {
  name    = "Alertmanager"
  service = pagerduty_service.p0.id
  vendor  = data.pagerduty_vendor.prometheus.id
}

resource "pagerduty_service_integration" "p1_alertmanager" {
  name    = "Alertmanager"
  service = pagerduty_service.p1.id
  vendor  = data.pagerduty_vendor.prometheus.id
}
