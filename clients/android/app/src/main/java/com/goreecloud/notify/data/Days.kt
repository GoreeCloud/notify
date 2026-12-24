package com.goreecloud.notify.data

import java.time.LocalDate
import java.time.ZoneId

/** The alerts of one day, newest first. */
data class AlertDay(val date: LocalDate, val alerts: List<StoredAlert>)

/** Sorts alerts into days as the person's own clock counts them. The list keeps its order. */
fun byDay(alerts: List<StoredAlert>, zone: ZoneId): List<AlertDay> =
    alerts.groupBy { it.alert.created.atZone(zone).toLocalDate() }.map { (date, day) -> AlertDay(date, day) }
