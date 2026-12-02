package mx.atlas.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Recordatorios por lugar: geocercas en los lugares guardados que tienen pendientes. */
object Geo {
    fun hasFine(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun hasBackground(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun pending(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 77, Intent(ctx, GeofenceReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

    @SuppressLint("MissingPermission")
    suspend fun currentLocation(ctx: Context): Location? {
        if (!hasFine(ctx)) return null
        val client = LocationServices.getFusedLocationProviderClient(ctx)
        return withTimeoutOrNull(20_000) {
            suspendCancellableCoroutine { cont ->
                client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
        }
    }

    /** Guarda la ubicación actual con un nombre. Devuelve un mensaje para el señor. */
    suspend fun savePlace(ctx: Context, nombre: String, tipo: String, radio: Int): String {
        if (!hasFine(ctx)) return "Necesito permiso de ubicación para guardar lugares. Actívelo en la app de Atlas."
        val loc = currentLocation(ctx) ?: return "No pude saber dónde está ahorita; intente de nuevo con el GPS prendido."
        Api.savePlace(nombre, tipo, loc.latitude, loc.longitude, radio)
        runCatching { sync(ctx) }
        return "ok"
    }

    @SuppressLint("MissingPermission")
    suspend fun sync(ctx: Context) {
        if (Prefs.token.isBlank() || !hasFine(ctx) || !hasBackground(ctx)) return
        val places = Api.geoPlaces()
        val client = LocationServices.getGeofencingClient(ctx)
        client.removeGeofences(pending(ctx))
        if (places.isEmpty()) return
        val fences = places.map { p ->
            Geofence.Builder()
                .setRequestId(p.id)
                .setCircularRegion(p.lat, p.lng, p.radius.coerceIn(100, 2000).toFloat())
                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
                .setNotificationResponsiveness(60_000)
                .build()
        }
        val req = GeofencingRequest.Builder()
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
            .addGeofences(fences)
            .build()
        client.addGeofences(req, pending(ctx))
    }
}

data class GeoPlace(val id: String, val name: String, val lat: Double, val lng: Double, val radius: Int)

class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val ev = GeofencingEvent.fromIntent(intent) ?: return
        if (ev.hasError() || ev.geofenceTransition != Geofence.GEOFENCE_TRANSITION_ENTER) return
        val ids = ev.triggeringGeofences?.map { it.requestId }.orEmpty()
        if (ids.isEmpty()) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                Speaker.init(ctx.applicationContext)
                for (id in ids) {
                    val (place, list) = runCatching { Api.geoEnter(id) }.getOrNull() ?: continue
                    if (list.isEmpty()) continue
                    val text = list.joinToString(". ")
                    val dicho = "Señor, ya que está en ${place.ifBlank { "este lugar" }}: $text"
                    ctx.getSystemService(NotificationManager::class.java).notify(
                        id.hashCode(),
                        NotificationCompat.Builder(ctx, AtlasApp.CH_ALERT)
                            .setSmallIcon(R.drawable.ic_stat_atlas)
                            .setContentTitle("Atlas · al llegar a ${place.ifBlank { "este lugar" }}")
                            .setContentText(text)
                            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                            .setPriority(NotificationCompat.PRIORITY_HIGH)
                            .setAutoCancel(true)
                            .build(),
                    )
                    AtlasState.add(Line(false, dicho, note = "Recordatorio por lugar"))
                    runCatching { Speaker.say(ctx.applicationContext, dicho) }
                }
                runCatching { Geo.sync(ctx) }
            } finally {
                pending.finish()
            }
        }
    }
}
