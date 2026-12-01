package com.victoragbara.imno_phone_receiver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Persists recorded indoor routes (keyframe images + image embeddings + directional labels)
 * to on-device storage and provides a realistic indoor corridor route generator for testing
 * and evaluation.
 */
class RouteRepository(private val context: Context) {

    private val routesRootDir: File
        get() = File(context.filesDir, "indoor_routes").apply { mkdirs() }

    fun listSavedRoutes(): List<NavigationRoute> {
        val root = routesRootDir
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: emptyList()
        val routes = mutableListOf<NavigationRoute>()
        for (dir in dirs) {
            val jsonFile = File(dir, "route.json")
            if (jsonFile.exists()) {
                runCatching {
                    val parsed = parseRouteJson(jsonFile.readText())
                    routes.add(parsed)
                }
            }
        }
        return routes.sortedByDescending { it.createdAtMs }
    }

    fun saveRoute(route: NavigationRoute) {
        val dir = File(routesRootDir, route.id).apply { mkdirs() }
        val jsonFile = File(dir, "route.json")
        jsonFile.writeText(serializeRouteJson(route).toString(2))
    }

    fun saveWaypointThumbnail(routeId: String, waypointIndex: Int, bitmap: Bitmap): String {
        val dir = File(routesRootDir, routeId).apply { mkdirs() }
        val thumbFile = File(dir, "wp_%03d.jpg".format(waypointIndex))
        val scaled = Bitmap.createScaledBitmap(bitmap, 160, 120, true)
        FileOutputStream(thumbFile).use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        }
        if (scaled !== bitmap) {
            scaled.recycle()
        }
        return thumbFile.absolutePath
    }

    fun loadWaypointThumbnail(imagePath: String?): Bitmap? {
        if (imagePath.isNullOrBlank()) return null
        val file = File(imagePath)
        if (!file.exists()) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    fun deleteRoute(routeId: String) {
        val dir = File(routesRootDir, routeId)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    /**
     * Ensures at least one complete indoor building route exists on disk so the user can
     * immediately test Navigation and Evaluation even before recording a custom route.
     */
    fun ensureDemoRouteExists(embeddingMode: EmbeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR): NavigationRoute {
        val existing = listSavedRoutes().firstOrNull { it.id == DEMO_ROUTE_ID && it.embeddingMode == embeddingMode }
        if (existing != null && existing.waypoints.isNotEmpty()) {
            return existing
        }
        val demoRoute = buildDemoIndoorRoute(embeddingMode)
        val dir = File(routesRootDir, demoRoute.id).apply { mkdirs() }
        val updatedWaypoints = demoRoute.waypoints.map { wp ->
            val pixels = generateCorridorWaypointPixels(wp.index, 160, 120)
            val bmp = Bitmap.createBitmap(pixels, 160, 120, Bitmap.Config.ARGB_8888)
            val path = saveWaypointThumbnail(demoRoute.id, wp.index, bmp)
            bmp.recycle()
            wp.copy(imagePath = path)
        }.toMutableList()
        val saved = demoRoute.copy(waypoints = updatedWaypoints)
        File(dir, "route.json").writeText(serializeRouteJson(saved).toString(2))
        return saved
    }

    companion object {
        const val DEMO_ROUTE_ID = "demo_building_route"

        data class WaypointBlueprint(
            val index: Int,
            val label: String,
            val direction: NavigationDirection,
            val wallHueR: Int,
            val wallHueG: Int,
            val wallHueB: Int,
            val signColorR: Int,
            val signColorG: Int,
            val signColorB: Int,
            val doorSide: Int, // -1 left, 0 both, 1 right, 2 double end door
            val vanishShiftX: Int,
            val stripePattern: Int
        )

        val DEMO_BLUEPRINTS = listOf(
            WaypointBlueprint(
                index = 0,
                label = "1. Main Atrium Entrance",
                direction = NavigationDirection.FORWARD,
                wallHueR = 205, wallHueG = 198, wallHueB = 180,
                signColorR = 30, signColorG = 140, signColorB = 220,
                doorSide = -1, vanishShiftX = 0, stripePattern = 1
            ),
            WaypointBlueprint(
                index = 1,
                label = "2. North Corridor & Notice Board",
                direction = NavigationDirection.FORWARD,
                wallHueR = 190, wallHueG = 205, wallHueB = 195,
                signColorR = 220, signColorG = 95, signColorB = 35,
                doorSide = 1, vanishShiftX = -4, stripePattern = 2
            ),
            WaypointBlueprint(
                index = 2,
                label = "3. Drinking Fountain Alcove",
                direction = NavigationDirection.SLIGHT_LEFT,
                wallHueR = 180, wallHueG = 195, wallHueB = 215,
                signColorR = 40, signColorG = 180, signColorB = 120,
                doorSide = 0, vanishShiftX = -10, stripePattern = 3
            ),
            WaypointBlueprint(
                index = 3,
                label = "4. West Hallway Intersection",
                direction = NavigationDirection.LEFT,
                wallHueR = 212, wallHueG = 185, wallHueB = 175,
                signColorR = 210, signColorG = 175, signColorB = 30,
                doorSide = -1, vanishShiftX = -14, stripePattern = 4
            ),
            WaypointBlueprint(
                index = 4,
                label = "5. Elevator Lobby & Directory",
                direction = NavigationDirection.FORWARD,
                wallHueR = 185, wallHueG = 185, wallHueB = 210,
                signColorR = 175, signColorG = 50, signColorB = 195,
                doorSide = 0, vanishShiftX = 2, stripePattern = 5
            ),
            WaypointBlueprint(
                index = 5,
                label = "6. Central Stairwell Landing",
                direction = NavigationDirection.STAIRS_UP,
                wallHueR = 198, wallHueG = 210, wallHueB = 182,
                signColorR = 45, signColorG = 195, signColorB = 205,
                doorSide = 1, vanishShiftX = 6, stripePattern = 6
            ),
            WaypointBlueprint(
                index = 6,
                label = "7. 3rd Floor Skybridge Corner",
                direction = NavigationDirection.RIGHT,
                wallHueR = 215, wallHueG = 198, wallHueB = 170,
                signColorR = 225, signColorG = 65, signColorB = 85,
                doorSide = 1, vanishShiftX = 13, stripePattern = 7
            ),
            WaypointBlueprint(
                index = 7,
                label = "8. CS Research Labs Wing",
                direction = NavigationDirection.FORWARD,
                wallHueR = 178, wallHueG = 208, wallHueB = 202,
                signColorR = 70, signColorG = 120, signColorB = 230,
                doorSide = -1, vanishShiftX = -3, stripePattern = 8
            ),
            WaypointBlueprint(
                index = 8,
                label = "9. Networking Lab Approach",
                direction = NavigationDirection.SLIGHT_RIGHT,
                wallHueR = 205, wallHueG = 185, wallHueB = 205,
                signColorR = 110, signColorG = 210, signColorB = 60,
                doorSide = 1, vanishShiftX = 9, stripePattern = 9
            ),
            WaypointBlueprint(
                index = 9,
                label = "10. Room 302 Destination Door",
                direction = NavigationDirection.DESTINATION,
                wallHueR = 192, wallHueG = 208, wallHueB = 190,
                signColorR = 30, signColorG = 215, signColorB = 100,
                doorSide = 2, vanishShiftX = 0, stripePattern = 10
            )
        )

        /**
         * Builds a complete 10-waypoint indoor route with precomputed VPR embeddings.
         */
        fun buildDemoIndoorRoute(
            embeddingMode: EmbeddingMode = EmbeddingMode.HYBRID_SPATIAL_VPR,
            illuminationNormalization: Boolean = true
        ): NavigationRoute {
            val waypoints = mutableListOf<RouteWaypoint>()
            val now = System.currentTimeMillis()
            for (bp in DEMO_BLUEPRINTS) {
                val pixels = generateCorridorWaypointPixels(bp.index, 64, 64)
                val extracted = VisualPlaceEmbeddingExtractor.extractFromRgbPixels(
                    pixels = pixels,
                    width = 64,
                    height = 64,
                    mode = embeddingMode,
                    illuminationNormalization = illuminationNormalization
                )
                waypoints.add(
                    RouteWaypoint(
                        index = bp.index,
                        id = "demo_wp_${bp.index}",
                        timestampMs = now + bp.index * 2000L,
                        direction = bp.direction,
                        label = bp.label,
                        embedding = extracted.embedding,
                        imagePath = null,
                        referenceBrightness = extracted.metrics.meanBrightness,
                        referenceEdgeDensity = extracted.metrics.edgeSharpness
                    )
                )
            }
            return NavigationRoute(
                id = DEMO_ROUTE_ID,
                name = "Building Tour: Atrium to Room 302",
                createdAtMs = now,
                embeddingMode = embeddingMode,
                waypoints = waypoints
            )
        }

        /**
         * Generates a distinct, structured indoor corridor scene for [waypointIndex] with
         * perspective ceiling/floor lines, wall textures, doorways, overhead lights, and signage.
         */
        fun generateCorridorWaypointPixels(
            waypointIndex: Int,
            width: Int = 64,
            height: Int = 64
        ): IntArray {
            val bp = DEMO_BLUEPRINTS[waypointIndex.mod(DEMO_BLUEPRINTS.size)]
            val pixels = IntArray(width * height)

            val vx = (width / 2) + (bp.vanishShiftX * width) / 64
            val vy = (height * (26 + (waypointIndex % 3) * 3)) / 64
            val endWallHalfW = max(6, (width * (10 + (waypointIndex % 4) * 2)) / 64)
            val endWallHalfH = max(6, (height * (11 + ((waypointIndex + 1) % 3) * 2)) / 64)

            for (y in 0 until height) {
                val dy = y - vy
                val row = y * width
                for (x in 0 until width) {
                    val dx = x - vx

                    val inEndWall = abs(dx) <= endWallHalfW && abs(dy) <= endWallHalfH
                    // Determine region: ceiling, floor, left wall, right wall, or far end wall
                    val normDx = abs(dx).toFloat() / max(1, endWallHalfW).toFloat()
                    val normDy = abs(dy).toFloat() / max(1, endWallHalfH).toFloat()

                    var r: Int
                    var g: Int
                    var b: Int

                    if (inEndWall) {
                        // Far end of corridor
                        r = bp.wallHueR - 25
                        g = bp.wallHueG - 25
                        b = bp.wallHueB - 20
                        // End door or window pattern
                        if (bp.doorSide == 2 && abs(dx) < endWallHalfW / 2 && dy > -endWallHalfH / 3) {
                            r = bp.signColorR
                            g = bp.signColorG
                            b = bp.signColorB
                        }
                    } else if (normDy > normDx && dy < 0) {
                        // Ceiling with recessed light panels
                        r = 215
                        g = 220
                        b = 225
                        val beamPeriod = max(3, height / (5 + (bp.stripePattern % 4)))
                        if (y % beamPeriod == 0 || abs(dx) < max(2, width / 18)) {
                            r = 248; g = 250; b = 255
                        }
                    } else if (normDy > normDx && dy >= 0) {
                        // Tiled corridor floor
                        val checker = ((x / max(2, width / 10)) + (y / max(2, height / 10)) + bp.stripePattern) % 2
                        r = if (checker == 0) 115 else 92
                        g = if (checker == 0) 118 else 96
                        b = if (checker == 0) 124 else 102
                    } else if (dx < 0) {
                        // Left wall
                        r = bp.wallHueR
                        g = bp.wallHueG
                        b = bp.wallHueB
                        // Dado rail / architectural wainscot stripe
                        val railY = vy + (abs(dx) * (bp.stripePattern % 3 + 1)) / 5
                        if (abs(y - railY) <= max(1, height / 28)) {
                            r = bp.signColorR
                            g = bp.signColorG
                            b = bp.signColorB
                        }
                        // Left doorframe / bulletin board
                        val doorCenterX = (width * (14 + (bp.stripePattern * 3) % 14)) / 64
                        if ((bp.doorSide == -1 || bp.doorSide == 0) &&
                            abs(x - doorCenterX) <= max(2, width / 14) &&
                            y in (height / 4)..(3 * height / 4)
                        ) {
                            r = (bp.signColorR + 60).coerceAtMost(255)
                            g = (bp.signColorG / 2)
                            b = (bp.signColorB / 2)
                        }
                    } else {
                        // Right wall
                        r = (bp.wallHueR - 12).coerceAtLeast(30)
                        g = (bp.wallHueG - 8).coerceAtLeast(30)
                        b = (bp.wallHueB + 10).coerceAtMost(245)

                        // Unique geometric signage / room plaque on right wall
                        val plaqueX = width - (width * (12 + (bp.stripePattern * 5) % 16)) / 64
                        val plaqueY = (height * (22 + (bp.stripePattern * 7) % 20)) / 64
                        if (abs(x - plaqueX) <= max(3, width / 11) && abs(y - plaqueY) <= max(3, height / 11)) {
                            r = bp.signColorR
                            g = bp.signColorG
                            b = bp.signColorB
                        }

                        // Right doorframe
                        val rightDoorX = width - (width * (18 + (bp.stripePattern * 2) % 10)) / 64
                        if ((bp.doorSide == 1 || bp.doorSide == 0) &&
                            abs(x - rightDoorX) <= max(2, width / 14) &&
                            y in (height / 3)..(4 * height / 5)
                        ) {
                            r = bp.signColorB
                            g = bp.signColorR
                            b = bp.signColorG
                        }
                    }

                    // Distinct vertical architectural pillars per waypoint index
                    val pillarSpacing = max(5, width / (4 + (bp.stripePattern % 5)))
                    if ((x + bp.stripePattern * 3) % pillarSpacing == 0 && y in (height / 5)..(4 * height / 5)) {
                        r = (r * 0.72f).toInt()
                        g = (g * 0.72f).toInt()
                        b = (b * 0.72f).toInt()
                    }

                    // Waypoint-specific upper-corridor architectural landmark (signage / window / mural)
                    val landmarkCellX = (bp.index % 5)
                    val landmarkCellY = (bp.index / 5)
                    val lx0 = (landmarkCellX * width) / 5 + width / 25
                    val lx1 = ((landmarkCellX + 1) * width) / 5 - width / 25
                    val ly0 = (landmarkCellY * (height / 2)) / 2 + height / 20
                    val ly1 = ((landmarkCellY + 1) * (height / 2)) / 2 - height / 20
                    if (x in lx0..lx1 && y in ly0..ly1) {
                        val border = (x == lx0 || x == lx1 || y == ly0 || y == ly1)
                        if (border) {
                            r = 25; g = 30; b = 35
                        } else {
                            r = bp.signColorR
                            g = bp.signColorG
                            b = bp.signColorB
                        }
                    }

                    pixels[row + x] = (0xFF shl 24) or
                        (r.coerceIn(0, 255) shl 16) or
                        (g.coerceIn(0, 255) shl 8) or
                        b.coerceIn(0, 255)
                }
            }
            return pixels
        }

        fun serializeRouteJson(route: NavigationRoute): JSONObject {
            val root = JSONObject()
            root.put("id", route.id)
            root.put("name", route.name)
            root.put("createdAtMs", route.createdAtMs)
            root.put("embeddingMode", route.embeddingMode.name)
            val wpArray = JSONArray()
            for (wp in route.waypoints) {
                val wpObj = JSONObject()
                wpObj.put("index", wp.index)
                wpObj.put("id", wp.id)
                wpObj.put("timestampMs", wp.timestampMs)
                wpObj.put("direction", wp.direction.name)
                wpObj.put("label", wp.label)
                wpObj.put("imagePath", wp.imagePath ?: "")
                wpObj.put("referenceBrightness", wp.referenceBrightness.toDouble())
                wpObj.put("referenceEdgeDensity", wp.referenceEdgeDensity.toDouble())
                if (wp.headingYawDeg != null && wp.headingYawDeg.isFinite()) {
                    wpObj.put("headingYawDeg", wp.headingYawDeg.toDouble())
                }
                val embArr = JSONArray()
                for (v in wp.embedding) {
                    embArr.put(v.toDouble())
                }
                wpObj.put("embedding", embArr)
                wpArray.put(wpObj)
            }
            root.put("waypoints", wpArray)
            return root
        }

        fun parseRouteJson(jsonString: String): NavigationRoute {
            val root = JSONObject(jsonString)
            val id = root.getString("id")
            val name = root.getString("name")
            val createdAtMs = root.optLong("createdAtMs", System.currentTimeMillis())
            val embeddingMode = EmbeddingMode.fromNameOrDefault(root.optString("embeddingMode"))
            val wpArray = root.optJSONArray("waypoints") ?: JSONArray()
            val waypoints = mutableListOf<RouteWaypoint>()
            for (i in 0 until wpArray.length()) {
                val wpObj = wpArray.getJSONObject(i)
                val embArr = wpObj.getJSONArray("embedding")
                val emb = FloatArray(embArr.length()) { idx -> embArr.getDouble(idx).toFloat() }
                val imgPath = wpObj.optString("imagePath", "").ifBlank { null }
                val rawYaw = if (wpObj.has("headingYawDeg") && !wpObj.isNull("headingYawDeg")) {
                    wpObj.optDouble("headingYawDeg", Double.NaN).takeIf { !it.isNaN() }?.toFloat()
                } else {
                    null
                }
                waypoints.add(
                    RouteWaypoint(
                        index = wpObj.optInt("index", i),
                        id = wpObj.optString("id", "wp_$i"),
                        timestampMs = wpObj.optLong("timestampMs", createdAtMs),
                        direction = NavigationDirection.fromNameOrDefault(wpObj.optString("direction")),
                        label = wpObj.optString("label", "Waypoint ${i + 1}"),
                        embedding = emb,
                        imagePath = imgPath,
                        referenceBrightness = wpObj.optDouble("referenceBrightness", 128.0).toFloat(),
                        referenceEdgeDensity = wpObj.optDouble("referenceEdgeDensity", 0.1).toFloat(),
                        headingYawDeg = rawYaw
                    )
                )
            }
            // Repair any latched direction runs from earlier auto-recordings using visual trajectory
            VisualPlaceEmbeddingExtractor.sanitizeLatchedRouteDirections(waypoints, id)
            return NavigationRoute(
                id = id,
                name = name,
                createdAtMs = createdAtMs,
                embeddingMode = embeddingMode,
                waypoints = waypoints
            )
        }
    }
}
