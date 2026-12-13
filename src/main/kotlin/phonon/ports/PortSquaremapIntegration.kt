/*
 * squaremap 港口图层
 *
 * 在 squaremap 网页地图上以锚点图标显示所有港口位置。
 */

package phonon.ports

import org.bukkit.Bukkit
import xyz.jpenilla.squaremap.api.BukkitAdapter
import xyz.jpenilla.squaremap.api.Key
import xyz.jpenilla.squaremap.api.MapWorld
import xyz.jpenilla.squaremap.api.Point
import xyz.jpenilla.squaremap.api.SimpleLayerProvider
import xyz.jpenilla.squaremap.api.SquaremapProvider
import xyz.jpenilla.squaremap.api.marker.Marker
import xyz.jpenilla.squaremap.api.marker.MarkerOptions
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

public object PortSquaremapIntegration {

    private val LAYER_KEY: Key = Key.of("bports_ports")
    private val ICON_KEY: Key = Key.of("bports_anchor")

    private var world: MapWorld? = null
    private var layer: SimpleLayerProvider? = null
    private var iconRegistered: Boolean = false

    public var enabled: Boolean = false
        private set

    /**
     * 注册港口图层。squaremap 不存在或未启用该世界时返回 false。
     */
    public fun enable(): Boolean {
        if ( enabled ) {
            return true
        }

        if ( Bukkit.getPluginManager().getPlugin("squaremap") === null ) {
            return false
        }

        val api = try {
            SquaremapProvider.get()
        } catch ( err: IllegalStateException ) {
            return false
        }

        val primary = Bukkit.getWorlds().firstOrNull() ?: return false
        val map = api.getWorldIfEnabled(BukkitAdapter.worldIdentifier(primary)).orElse(null) ?: return false

        // 注册锚点图标
        if ( !iconRegistered ) {
            api.iconRegistry().register(ICON_KEY, loadIcon())
            iconRegistered = true
        }

        val provider = SimpleLayerProvider.builder("港口")
            .showControls(true)
            .defaultHidden(false)
            .layerPriority(110)
            .zIndex(110)
            .build()
        map.layerRegistry().register(LAYER_KEY, provider)

        world = map
        layer = provider
        enabled = true
        update()
        return true
    }

    /**
     * 已启用则刷新标记，未启用则尝试启用。
     */
    public fun refresh() {
        if ( enable() ) {
            update()
        }
    }

    public fun disable() {
        if ( !enabled ) {
            return
        }

        val registry = world?.layerRegistry()
        if ( registry?.hasEntry(LAYER_KEY) == true ) {
            registry.unregister(LAYER_KEY)
        }

        if ( iconRegistered ) {
            val iconRegistry = SquaremapProvider.get().iconRegistry()
            if ( iconRegistry.hasEntry(ICON_KEY) ) {
                iconRegistry.unregister(ICON_KEY)
            }
            iconRegistered = false
        }

        layer = null
        world = null
        enabled = false
    }

    /**
     * 按当前港口列表重建标记。
     */
    public fun update() {
        val provider = layer ?: return
        provider.clearMarkers()

        for ( (name, port) in Ports.ports ) {
            val point = Point.of(port.locX.toDouble() + 0.5, port.locZ.toDouble() + 0.5)
            val marker = Marker.icon(point, ICON_KEY, 24, 24)
                .markerOptions(MarkerOptions.builder().clickTooltip(tooltip(name, port)))
            provider.addMarker(Key.of("bports_${name}"), marker)
        }
    }

    private fun tooltip(name: String, port: Port): String {
        val groups = port.groups
            .mapNotNull { Ports.portGroups.getOrNull(it)?.name }
            .joinToString("、") { escape(it) }

        return buildString {
            append("<b>港口 ${escape(name)}</b>")
            if ( groups.isNotEmpty() ) {
                append("<br>分组：${groups}")
            }
            append("<br>x: ${port.locX} · z: ${port.locZ}")
            append(if ( port.isPublic ) "<br>公共港口" else "<br>私有港口")
        }
    }

    private fun escape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    /**
     * 读取插件内置锚点图标，失败时绘制简易图标兜底。
     */
    private fun loadIcon(): BufferedImage {
        try {
            PortSquaremapIntegration::class.java.getResourceAsStream("/marker/anchor.png")?.use { stream ->
                return ImageIO.read(stream)
            }
        } catch ( err: Exception ) {
            // 使用兜底图标
        }
        return drawFallbackIcon()
    }

    private fun drawFallbackIcon(): BufferedImage {
        val image = BufferedImage(24, 24, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color(30, 30, 30, 220)
            g.fillOval(1, 1, 22, 22)
            g.color = Color(255, 200, 60)
            g.fillOval(3, 3, 18, 18)
            g.color = Color(40, 40, 40)
            g.font = Font("SansSerif", Font.BOLD, 14)
            g.drawString("P", 8, 18)
        } finally {
            g.dispose()
        }
        return image
    }
}
