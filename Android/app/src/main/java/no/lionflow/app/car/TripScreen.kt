package no.lionflow.app.car

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.car.app.CarContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import no.lionflow.app.R
import no.lionflow.app.car.ui.Hit
import no.lionflow.app.car.ui.Kit
import no.lionflow.app.car.ui.MapView
import no.lionflow.app.car.ui.Tone
import no.lionflow.app.car.ui.TripModel
import no.lionflow.app.car.ui.TripPaint
import no.lionflow.app.plan.Place
import no.lionflow.app.plan.Planner
import no.lionflow.app.plan.SavedRoutes
import no.lionflow.app.ui.fmtDistance
import no.lionflow.app.ui.l10n.L10n
import no.lionflow.app.ui.l10n.TimeFmt
import no.lionflow.app.ui.l10n.tr
import kotlin.math.roundToInt

/**
 * A trip on the car screen: a card with what is left and the battery now and at the next stop, the route on a map
 * with the charging stops and the car, and a line showing how far along the car is.
 *
 * It shows either a trip saved on the phone, or one planned here, to a place picked in the car: then the screen
 * first shows that it is planning, and the trip when the plan is there. The car is asked for a fresh status every
 * 10 seconds while this is on show.
 */
internal class TripScreen private constructor(ctx: CarContext, ui: CarUi, private val savedId: Long?, private val dest: Place?) : DrawnScreen(ctx, ui) {
    companion object {
        /** A trip saved on the phone. */
        fun saved(ctx: CarContext, ui: CarUi, id: Long) = TripScreen(ctx, ui, id, null)
        /** A trip to [dest], planned now from where the car is, with its battery now. */
        fun plan(ctx: CarContext, ui: CarUi, dest: Place) = TripScreen(ctx, ui, null, dest)
    }

    private val app = CarHub.app(carContext)
    private val planner: Planner? = if (dest != null) Planner(lifecycleScope, app, { CarHub.status.value }, { CarHub.trips.value.orEmpty() }, { null }) else null

    /** The planned trip in the form the car screen shows, and the plan it was made from. */
    private var planned: SavedRoutes.Saved? = null
    private var plannedFrom: Any? = null
    private var waitingForCar = false
    private var phase = 0f

    init {
        if (planner != null && dest != null) {
            planner.to = dest
            lifecycleScope.launch {
                // The trip starts where the car is: wait for the car's status if it hasn't come yet.
                if (CarHub.status.value == null) {
                    waitingForCar = true
                    CarHub.refresh(carContext)
                    withTimeoutOrNull(20_000L) { CarHub.status.first { it != null } }
                    waitingForCar = false
                }
                planner.go()
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { combine(CarHub.status, CarHub.message, CarHub.loading) { _, _, _ -> Unit }.collect { redraw() } }
                launch { while (true) { CarHub.refresh(carContext, force = true); CarHub.askCar(carContext); delay(10_000L) } }
                // The phone's GPS and the car's speed: the car's place on the route and the speed follow live.
                launch { combine(ui.guard.fix, ui.guard.speed, CarHub.live) { _, _, _ -> Unit }.collect { redraw() } }
                launch { while (true) { delay(1_000L); ui.guard.update() } }
                // A saved trip deleted on the phone: nothing left to show here.
                if (savedId != null) launch { SavedRoutes.changes.drop(1).collect { if (SavedRoutes.all(carContext).none { it.id == savedId }) goBack() } }
                // The planner's state is watched here; while it works, a mark goes round.
                if (planner != null) launch {
                    var seen: Any? = null
                    while (true) {
                        val key = Triple(planner.busy, planner.plan, planner.error)
                        val waiting = planner.plan == null && planner.error == null
                        if (waiting) phase = (phase + 0.07f) % 1f
                        if (key != seen || waiting) {
                            // The plan has come: the zoom and 3D buttons go on the map.
                            if (key != seen && planner.plan != null) invalidate()
                            seen = key; redraw()
                        }
                        delay(if (waiting) 90L else 300L)
                    }
                }
            }
        }
    }

    override fun shown() { if (mapKey != null && mapPic == null && mapJob == null) startMap() }

    override fun buttons(): List<Btn> {
        val refresh = Btn(R.drawable.ic_car_refresh) {
            if (planner != null && planner.plan == null && planner.error != null) planner.go()
            else {
                savedId?.let { SavedRoutes.resetProgress(carContext, it) }
                CarHub.refresh(carContext, force = true)
            }
        }
        // Driving there: LionFlow doesn't navigate, so this hands the destination to Google Maps / Waze.
        // An icon, not a text: Android Auto turns down a text button in this strip, and it would be left out.
        val go = destination()?.let { (name, la, lo) -> Btn(R.drawable.ic_car_navigate) { carContext.navigateTo(name, la, lo) } }
        // A trip planned here: its choices (route, round trip, battery levels) and saving it, as on the phone.
        val p = planner
        val rest = if (p != null && p.plan != null) listOf(Btn(R.drawable.ic_car_tune) { screenManager.push(TripOptionsScreen(carContext, p)) }, refresh) else listOf(refresh)
        return listOfNotNull(go) + rest
    }

    /** Where the trip ends: the place picked in the car, or the last point of the saved trip. */
    private fun destination(): Triple<String, Double, Double>? {
        dest?.let { return Triple(it.name, it.lat, it.lon) }
        val r = SavedRoutes.all(carContext).firstOrNull { it.id == savedId } ?: return null
        if (r.lat.isEmpty() || r.lon.isEmpty()) return null
        return Triple(r.name, r.lat.last(), r.lon.last())
    }

    override fun tapped(key: String) { if (key == TripPaint.RETRY) planner?.go() }

    // ---------------- zoom and 3D ----------------

    /** 0: the whole route; 1–4: closer and closer around the car, following it. */
    private var zoom = 0
    private var tilt = false
    /** How far from the car to the top and bottom edge of the map, in metres, at each zoom. */
    private val reach = doubleArrayOf(0.0, 9000.0, 3000.0, 1000.0, 350.0)

    override fun mapButtons(): List<Btn> {
        if (route() == null) return emptyList()
        return listOf(
            Btn(R.drawable.ic_car_plus) { if (zoom < reach.size - 1) { zoom++; mapChanged() } },
            Btn(R.drawable.ic_car_minus) { if (zoom > 0) { zoom--; if (zoom == 0) tilt = false; mapChanged() } },
            // 3D follows the car close up; back to 2D keeps the zoom.
            Btn(if (tilt) R.drawable.ic_car_2d else R.drawable.ic_car_3d) { tilt = !tilt; if (tilt && zoom == 0) zoom = 2; mapChanged() },
        )
    }

    private fun mapChanged() { mapKey = null; followPic = null; invalidate(); redraw() }

    /** Which way the car drives: the GPS heading while it moves, else along the route ahead. */
    private var heading = 0f

    private fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2); val dl = Math.toRadians(lon2 - lon1)
        val y = Math.sin(dl) * Math.cos(p2); val x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl)
        return ((Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0).toFloat()
    }

    private fun updateHeading(r: SavedRoutes.Saved, at: Int, fix: android.location.Location?) {
        val target = if (fix != null && fix.hasBearing() && fix.speed > 2f) fix.bearing else {
            // Along the route: towards a point some 60 m ahead.
            val n = minOf(r.lat.size, r.lon.size)
            var j = at + 1
            while (j < n - 1 && no.lionflow.app.model.ChargeLog.distanceM(r.lat[at], r.lon[at], r.lat[j], r.lon[j]) < 60.0) j++
            if (j < n) bearing(r.lat[at], r.lon[at], r.lat[j], r.lon[j]) else heading
        }
        // Turned a part of the way each time, so the map doesn't jump.
        var d = ((target - heading + 540f) % 360f) - 180f
        if (kotlin.math.abs(d) < 2f) d = 0f
        heading = (heading + d * 0.5f + 360f) % 360f
    }

    /** The map picture close around the car, with the area it shows. */
    private var followPic: Bitmap? = null
    private var followView: MapView? = null
    private var followJob: kotlinx.coroutines.Job? = null
    private var followFor: String? = null

    /** The area around [lat], [lon] for a picture reaching [r] picture pixels from it, at the zoom now, for [map]. */
    private fun followArea(lat: Double, lon: Double, r: Float, map: android.graphics.RectF): MapView {
        // Picture pixels per mercator unit: [reach] metres from the car to the top edge of the map.
        val metresPerUnit = 40_075_016.7 * Math.cos(Math.toRadians(lat))
        val perUnit = (map.height() / 2.0) / (reach[zoom] / metresPerUnit)
        val span = 2.0 * r / perUnit
        val cx = MapView.mx(lon); val cy = MapView.my(lat)
        return MapView(android.graphics.RectF(0f, 0f, 2f * r, 2f * r), MapView.lon(cx - span / 2), MapView.lon(cx + span / 2), MapView.lat(cy - span / 2), MapView.lat(cy + span / 2))
    }

    /** The view close around the car, and a new map picture when the car has come far from the middle of the last one. */
    private fun follow(r: SavedRoutes.Saved, lat: Double, lon: Double, k: Kit): TripModel.Follow {
        val map = TripPaint.layout(k).map
        val reachPx = TripPaint.followReach(map, tilt)
        val key = "$zoom:$tilt:${map.width().toInt()}x${map.height().toInt()}:${k.pal.dark}"
        var v = followView
        if (v == null || followFor != key) { v = followArea(lat, lon, reachPx, map); followView = v; followFor = key; followPic = null; fetchFollow(v, k.pal.dark, key) }
        else {
            // Moved a quarter of the way to the edge: a picture around where the car is now.
            val dx = v.x(lon) - v.box.centerX(); val dy = v.y(lat) - v.box.centerY()
            if (Math.hypot(dx.toDouble(), dy.toDouble()) > reachPx * 0.25 && followJob == null) fetchFollow(followArea(lat, lon, reachPx, map), k.pal.dark, key)
        }
        val shown = followView ?: v
        return TripModel.Follow(shown, shown.x(lon), shown.y(lat), heading, tilt)
    }

    private fun fetchFollow(v: MapView, dark: Boolean, key: String) {
        if (!showing) return
        followJob?.cancel()
        val app = carContext.applicationContext
        // A big picture is fetched a bit less sharp: it is turned and laid back anyway.
        val scale = maxOf(1f, v.box.width() / 1400f)
        followJob = lifecycleScope.launch {
            val pic = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { CarMap.picture(app, v, dark, scale) } }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Throwable) { ui.log("follow map", e); null }
            followJob = null
            if (followFor != key) return@launch
            if (pic != null) { followPic = pic; followView = v; redraw() }
        }
    }

    private fun clock(ms: Long): String = java.text.SimpleDateFormat(TimeFmt.pattern("HH:mm"), L10n.locale).format(java.util.Date(ms))

    /** The trip to show, when there is one. */
    private fun route(): SavedRoutes.Saved? {
        if (savedId != null) return SavedRoutes.all(carContext).firstOrNull { it.id == savedId }
        val p = planner ?: return null
        val plan = p.plan ?: return null
        if (plan !== plannedFrom || planned == null) { planned = p.preview(); plannedFrom = plan }
        return planned
    }

    override fun draw(c: Canvas, k: Kit, pressed: String?, hits: MutableList<Hit>) {
        val r = route()
        val title = dest?.name?.ifBlank { null } ?: r?.name ?: tr("Trip")
        val (status, tone) = carStatusLine()
        val m: TripModel = when {
            r != null && r.lat.size >= 2 -> ready(r, title, status, tone, k)
            savedId != null -> TripModel(tr("Saved routes"), "", Tone.MUTED, TripModel.FAILED, tr("This route was deleted."))
            planner?.error != null -> {
                val e = planner.error ?: ""
                TripModel(title, "", Tone.MUTED, TripModel.FAILED, tr(if (e == "Choose where the trip starts") "The car hasn't shared its position" else e), tr("Try again"))
            }
            else -> TripModel(title, "", Tone.MUTED, TripModel.WAIT, tr(if (waitingForCar) "Getting the car's status…" else planner?.busy ?: "Planning…"), phase = phase)
        }
        TripPaint.draw(c, k, m, pressed, hits)
    }

    private fun ready(r: SavedRoutes.Saved, title: String, status: String, tone: Int, k: Kit): TripModel {
        val s = app.settings.value
        val st = CarHub.status.value
        // Where the car is: the phone's GPS when it has a fresh fix (it rides along), else where the car last reported.
        val fix = ui.guard.fix.value?.takeIf { System.currentTimeMillis() - it.time < 30_000L }
        val lat = fix?.latitude ?: st?.lat; val lon = fix?.longitude ?: st?.lon
        val nowPct = CarHub.live.value.pct ?: st?.batteryPct
        val live = SavedRoutes.live(carContext, r, lat, lon, nowPct)
        val next = live.nextStop
        val offRoute = lat != null && live.offRouteKm >= 3.0
        val plan = planner?.plan

        val note: String?; val noteTone: Int
        when {
            plan != null && !plan.ok -> {
                note = if ((planner?.startNow() ?: 100) <= (planner?.minPct ?: 0)) tr("The battery is at or below your minimum")
                    else tr("No fast charger within reach after {0}").replace("{0}", fmtDistance(plan.failKm, s))
                noteTone = Tone.BAD
            }
            offRoute -> { note = tr("The car is {0} from the route").replace("{0}", fmtDistance(live.offRouteKm, s)); noteTone = Tone.WARN }
            else -> { note = null; noteTone = Tone.MUTED }
        }

        updateHeading(r, live.at, fix)
        val follow = if (zoom > 0 && lat != null && lon != null) follow(r, lat, lon, k) else null

        val stops = r.stops.map { sp ->
            val passed = sp.idx <= live.at
            val isNext = sp === next
            TripModel.Stop(sp.lat, sp.lon, sp.km, passed, isNext, if (passed) null else if (isNext) live.pctAtNext else sp.arrivePct.takeIf { it > 0 }, about = !isNext)
        }
        val left = if (live.stopsLeft == 1) tr("1 stop left") else tr("{0} stops left").replace("{0}", "${live.stopsLeft}")

        // The map behind the route: asked for once per route, size and look, and drawn when it has come.
        val layout = TripPaint.layout(k)
        val view = TripPaint.view(layout, r.lat, r.lon)
        val key = "${r.id}:${layout.map.width().toInt()}x${layout.map.height().toInt()}:${k.pal.dark}"
        if (key != mapKey) {
            mapKey = key; mapPic = null; mapTries = 0
            mapView = view; mapDark = k.pal.dark
            main.post { startMap() }
        }

        return TripModel(
            title, status, tone, TripModel.READY,
            big = fmtDistance(live.leftKm, s), bigUnit = tr("left"),
            eta = live.minLeft?.let { tr("≈ {0} · arrive {1}").replace("{0}", carDuration(it)).replace("{1}", clock(System.currentTimeMillis() + (it * 60_000).toLong())) } ?: "",
            nowPct = nowPct, nowLabel = tr("Now"),
            thenPct = live.pctAtNext, thenLabel = tr(if (next != null) "Next stop" else "Arrival"),
            stopTitle = next?.name ?: tr("No charging stops left"),
            stopSub = if (next != null) tr("In {0}").replace("{0}", fmtDistance(live.toNextKm ?: 0.0, s)) + " · " + left else tr("Straight to the destination"),
            stopLive = next != null,
            note = note, noteTone = noteTone,
            lat = r.lat, lon = r.lon, km = r.km, at = live.at, showCar = lat != null && lon != null && !offRoute,
            speed = ui.guard.speed.value?.let { v -> if (s.distanceUnit == "mi") (v * 2.23694f).roundToInt() else (v * 3.6f).roundToInt() },
            speedUnit = if (s.distanceUnit == "mi") "mph" else "km/h",
            stops = stops, endPct = live.pctAtEnd,
            // A round trip ends where it started: no name at the end of the line then.
            destName = if (r.name.trimEnd().endsWith("⇄")) "" else r.name.substringAfterLast("→ ").trim(), totalLabel = fmtDistance(r.totalKm, s),
            map = if (follow != null) followPic else mapPic, credit = CarMap.CREDIT,
            follow = follow,
        )
    }

    // ---------------- the map picture ----------------

    /** The map behind the route, made once per route, size and look, on a background thread. */
    private var mapPic: Bitmap? = null
    private var mapKey: String? = null
    private var mapView: MapView? = null
    private var mapDark = true
    private var mapTries = 0
    private var mapJob: kotlinx.coroutines.Job? = null

    private fun startMap() {
        val key = mapKey ?: return
        val v = mapView ?: return
        if (!showing || mapPic != null) return
        mapJob?.cancel()
        mapTries++
        val dark = mapDark
        val app = carContext.applicationContext
        mapJob = lifecycleScope.launch {
            val pic = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { CarMap.picture(app, v, dark) } }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Throwable) { ui.log("map picture", e); null }
            mapJob = null
            if (mapKey != key) return@launch
            if (pic != null) { mapPic = pic; redraw() }
            else if (mapTries < 3) { delay(8_000L); if (mapKey == key && mapPic == null && showing) startMap() }
        }
    }
}
