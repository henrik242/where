package no.synth.where.ui.map.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import no.synth.where.data.geo.LatLng
import no.synth.where.data.geo.LatLngBounds
import no.synth.where.ui.map.FollowPose
import no.synth.where.ui.map.MapZoomLevels
import org.maplibre.compose.camera.CameraAnimation
import org.maplibre.compose.camera.CameraFit
import org.maplibre.compose.camera.CameraPosition
import org.maplibre.compose.camera.CameraUpdate
import org.maplibre.compose.map.MapState
import org.maplibre.compose.util.DpPadding
import org.maplibre.spatialk.geojson.BoundingBox
import org.maplibre.spatialk.geojson.Position

/**
 * Imperative camera handle over a maplibre-compose [MapState], replacing the camera parts of the
 * old per-platform MapViewProvider. Bound to a live map by [WhereComposeMap]; calls before binding
 * are dropped.
 */
class WhereMapController {
    internal var state: MapState? by mutableStateOf(null)
    internal var scope: CoroutineScope? = null

    private val position: CameraPosition?
        get() = state?.cameraPosition

    val cameraCenter: LatLng?
        get() = position?.center?.let { LatLng(it.latitude, it.longitude) }

    val cameraZoom: Double
        get() = position?.zoom ?: 0.0

    val cameraBearing: Double
        get() = position?.bearing ?: 0.0

    /** True once bound to a live map; observable, so effects can wait for the map to attach. */
    val isAttached: Boolean
        get() = state != null

    /** Camera animations in flight; the follow step yields to them so it doesn't cancel them. */
    private var animations = 0

    private fun launch(block: suspend () -> Unit) {
        scope?.launch {
            animations++
            try {
                block()
            } finally {
                animations--
            }
        }
    }

    /** Zoom in to at least [minZoom], e.g. when engaging follow from a zoomed-out overview. */
    fun zoomToAtLeast(minZoom: Double) = launch {
        if (cameraZoom < minZoom) state?.animateCamera(CameraUpdate(zoom = minZoom))
    }

    /** WGS84 position under a screen point, for gesture→map hit resolution. Null if not attached. */
    fun screenToLatLng(offset: DpOffset): LatLng? =
        state?.viewport?.positionFromScreenLocation(offset)?.let { LatLng(it.latitude, it.longitude) }

    /** Jump (no animation) so opening a point or search result lands immediately. */
    fun setCamera(latitude: Double, longitude: Double, zoom: Double) {
        state?.setCameraPosition(
            CameraPosition(center = Position(longitude = longitude, latitude = latitude), zoom = zoom)
        )
    }

    fun panTo(latitude: Double, longitude: Double) {
        launch {
            state?.animateCamera(
                CameraUpdate(center = Position(longitude = longitude, latitude = latitude))
            )
        }
    }

    fun zoomIn() = launch { state?.animateCamera(CameraUpdate(zoom = cameraZoom + 1.0)) }

    fun zoomOut() = launch { state?.animateCamera(CameraUpdate(zoom = cameraZoom - 1.0)) }

    fun resetNorth() = launch { state?.animateCamera(CameraUpdate(bearing = 0.0)) }

    /**
     * One frame of a follow mode: moves the camera to the pose [next] makes of its current one.
     * False once [next] has nothing left to do; skipped (true) while an animation such as a zoom button runs.
     */
    fun followStep(next: (FollowPose) -> FollowPose?): Boolean {
        if (animations > 0) return true
        val cur = position ?: return true
        val pose = next(FollowPose(LatLng(cur.center.latitude, cur.center.longitude), cur.bearing)) ?: return false
        state?.setCameraPosition(
            cur.copy(center = Position(longitude = pose.center.longitude, latitude = pose.center.latitude), bearing = pose.bearing)
        )
        return true
    }

    /** Fit [bounds], optionally clamping in from the computed zoom (e.g. a lone friend dot), then back off [zoomOut] levels. */
    fun animateToBounds(bounds: LatLngBounds, maxZoom: Double? = null, zoomOut: Double = 0.0) {
        launch {
            val s = state ?: return@launch
            // A single point (or lone fix) has zero-area bounds that fitting can't zoom sensibly, so
            // center on it at a fixed zoom instead.
            if (bounds.isPoint) {
                s.animateCamera(
                    CameraUpdate(
                        center = Position(longitude = bounds.west, latitude = bounds.south),
                        zoom = maxZoom ?: MapZoomLevels.SINGLE_POINT,
                    ),
                    CameraAnimation.Ease.Standard,
                )
                return@launch
            }
            val box =
                BoundingBox(
                    west = bounds.west,
                    south = bounds.south,
                    east = bounds.east,
                    north = bounds.north,
                )
            // Null when the padding leaves no room to fit: keep the camera.
            val fitted = s.cameraForBounds(box, CameraFit(fitPadding = DEFAULT_FIT_PADDING)) ?: return@launch
            val clamped =
                if (maxZoom != null && fitted.zoom > maxZoom) fitted.copy(zoom = maxZoom) else fitted
            s.animateCamera(CameraUpdate(center = clamped.center, zoom = clamped.zoom - zoomOut), CameraAnimation.Ease.Standard)
        }
    }

    private companion object {
        val DEFAULT_FIT_PADDING = DpPadding(48.dp, 48.dp, 48.dp, 48.dp)
    }
}
