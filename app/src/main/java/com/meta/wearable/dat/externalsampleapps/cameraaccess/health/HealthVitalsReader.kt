/*
 * KAN-249: lecturas de Health Connect para el reloj DM56 (GloryFit Pro).
 * GloryFit Pro escribe pulso y oxigenacion en Health Connect; Faro las lee para responder
 * por voz a preguntas como "¿como tengo el pulso?" o "¿cuanto oxigeno tengo?".
 */

package com.meta.wearable.dat.externalsampleapps.cameraaccess.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class HealthVitals(
    val heartRateBpm: Long? = null,
    val heartRateAt: String? = null,
    val heartRateAgeMinutes: Long? = null,
    val oxygenPercent: Double? = null,
    val oxygenAt: String? = null,
    val oxygenAgeMinutes: Long? = null,
    val stepsToday: Long? = null,
    val distanceMetersToday: Double? = null,
    val caloriesToday: Double? = null,
    val sleepMinutesLastNight: Long? = null,
    val success: Boolean = false,
    val status: String = "unavailable",
    val message: String = "",
)

class HealthVitalsReader(private val context: Context) {

  val permissions: Set<String> =
      setOf(
          HealthPermission.getReadPermission(HeartRateRecord::class),
          HealthPermission.getReadPermission(OxygenSaturationRecord::class),
          HealthPermission.getReadPermission(StepsRecord::class),
          HealthPermission.getReadPermission(DistanceRecord::class),
          HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
          HealthPermission.getReadPermission(SleepSessionRecord::class),
      )

  fun isAvailable(): Boolean =
      HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

  suspend fun hasPermissions(): Boolean {
    if (!isAvailable()) return false
    return runCatching {
          HealthConnectClient.getOrCreate(context)
              .permissionController
              .getGrantedPermissions()
              .containsAll(permissions)
        }
        .getOrDefault(false)
  }

  suspend fun latest(): HealthVitals {
    if (!isAvailable()) {
      return HealthVitals(
          status = "unavailable",
          message = "Health Connect no esta disponible en este movil",
      )
    }
    val client = HealthConnectClient.getOrCreate(context)
    if (!hasPermissions()) {
      return HealthVitals(
          status = "permission_required",
          message = "Falta permiso de salud en el movil para leer el reloj",
      )
    }
    val now = Instant.now()
    val from = now.minusSeconds(48 * 3600)
    val zone = ZoneId.systemDefault()

    val heartRate =
        runCatching {
              client
                  .readRecords(
                      ReadRecordsRequest(
                          recordType = HeartRateRecord::class,
                          timeRangeFilter = TimeRangeFilter.between(from, now),
                      )
                  )
                  .records
                  .flatMap { record -> record.samples.map { it to record } }
                  .maxByOrNull { it.first.time }
            }
            .getOrNull()

    val oxygen =
        runCatching {
              client
                  .readRecords(
                      ReadRecordsRequest(
                          recordType = OxygenSaturationRecord::class,
                          timeRangeFilter = TimeRangeFilter.between(from, now),
                      )
                  )
                  .records
                  .maxByOrNull { it.time }
            }
            .getOrNull()

    val startOfDay = LocalDate.now(zone).atStartOfDay(zone).toInstant()
    val steps =
        runCatching {
              client
                  .readRecords(
                      ReadRecordsRequest(
                          recordType = StepsRecord::class,
                          timeRangeFilter = TimeRangeFilter.between(startOfDay, now),
                      )
                  )
                  .records
                  .sumOf { it.count }
            }
            .getOrNull()

    val distanceMeters =
        runCatching {
              client
                  .readRecords(
                      ReadRecordsRequest(
                          recordType = DistanceRecord::class,
                          timeRangeFilter = TimeRangeFilter.between(startOfDay, now),
                      )
                  )
                  .records
                  .sumOf { it.distance.inMeters }
            }
            .getOrNull()

    val calories =
        runCatching {
              client
                  .readRecords(
                      ReadRecordsRequest(
                          recordType = TotalCaloriesBurnedRecord::class,
                          timeRangeFilter = TimeRangeFilter.between(startOfDay, now),
                      )
                  )
                  .records
                  .sumOf { it.energy.inKilocalories }
            }
            .getOrNull()

    val sleepMinutes =
        runCatching {
              val sleepFrom = startOfDay.minusSeconds(12 * 3600)
              client
                  .readRecords(
                      ReadRecordsRequest(
                          recordType = SleepSessionRecord::class,
                          timeRangeFilter = TimeRangeFilter.between(sleepFrom, now),
                      )
                  )
                  .records
                  .sumOf { java.time.Duration.between(it.startTime, it.endTime).toMinutes() }
            }
            .getOrNull()
            ?.takeIf { it > 0 }

    val heartRateAt = heartRate?.first?.time
    val oxygenAt = oxygen?.time
    val oxygenValue =
        oxygen?.percentage?.let {
          val raw = it.value
          if (raw <= 1.0) raw * 100.0 else raw
        }

    val parts = mutableListOf<String>()
    if (heartRate != null) {
      parts += "pulso ${heartRate.first.beatsPerMinute} pulsaciones por minuto"
    }
    if (oxygenValue != null) {
      parts += "oxigeno al ${String.format("%.1f", oxygenValue)} por ciento"
    }
    val message =
        if (parts.isEmpty()) {
          "No hay datos recientes del reloj en el movil"
        } else {
          parts.joinToString(", ")
        }

    return HealthVitals(
        heartRateBpm = heartRate?.first?.beatsPerMinute,
        heartRateAt = heartRateAt?.toString(),
        heartRateAgeMinutes = heartRateAt?.let { java.time.Duration.between(it, now).toMinutes() },
        oxygenPercent = oxygenValue,
        oxygenAt = oxygenAt?.toString(),
        oxygenAgeMinutes = oxygenAt?.let { java.time.Duration.between(it, now).toMinutes() },
        stepsToday = steps,
        distanceMetersToday = distanceMeters,
        caloriesToday = calories,
        sleepMinutesLastNight = sleepMinutes,
        success = heartRate != null || oxygenValue != null || steps != null || distanceMeters != null || calories != null || sleepMinutes != null,
        status = if (heartRate != null || oxygenValue != null || steps != null || distanceMeters != null || calories != null || sleepMinutes != null) "ok" else "no_data",
        message = message,
    )
  }
}
