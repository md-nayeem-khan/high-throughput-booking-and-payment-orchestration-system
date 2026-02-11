output "p0_routing_key" {
  description = "Events API v2 key of the P0 service: Alertmanager's pagerduty-p0-routing-key"
  value       = pagerduty_service_integration.p0_alertmanager.integration_key
  sensitive   = true
}

output "p1_routing_key" {
  description = "Events API v2 key of the P1 service: Alertmanager's pagerduty-p1-routing-key"
  value       = pagerduty_service_integration.p1_alertmanager.integration_key
  sensitive   = true
}

output "schedule_ids" {
  description = "The rotations' ids (PagerDuty: People > On-Call Schedules)"
  value = {
    primary   = pagerduty_schedule.primary.id
    secondary = pagerduty_schedule.secondary.id
  }
}
