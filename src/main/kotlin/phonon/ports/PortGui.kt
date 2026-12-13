/*
 * 港口 GUI
 *
 * - 点击港口区块内的讲台打开港口名录（箱子界面，可翻页显示所有港口）
 * - 名录中下方的讲台物品由港口归属城镇的镇长/官员点击，进入权限设置
 * - 权限设置可开关单个国家，或直接把港口对所有外来者关闭
 */

package phonon.ports

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import phonon.bnodes.Nodes
import phonon.bnodes.constants.DiplomaticRelationship
import java.util.UUID

public class PortGui(private val plugin: Plugin): Listener {

    private enum class Screen {
        DIRECTORY,
        ACCESS
    }

    private class Holder(
        val playerId: UUID,
        val screen: Screen,
        val port: Port,
        val page: Int
    ): InventoryHolder {
        lateinit var inv: Inventory
        override fun getInventory(): Inventory = this.inv
    }

    private val PORTS_PER_PAGE = 45
    private val NATIONS_PER_PAGE = 36

    /**
     * 右键港口区块内的讲台，打开港口名录
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public fun onInteract(event: PlayerInteractEvent) {
        if ( event.action != Action.RIGHT_CLICK_BLOCK ) {
            return
        }
        if ( event.hand == EquipmentSlot.OFF_HAND ) {
            return
        }

        val block = event.clickedBlock ?: return
        if ( block.type != Material.LECTERN ) {
            return
        }

        val chunkX = block.x shr 4
        val chunkZ = block.z shr 4
        val port = Ports.ports.values.firstOrNull { it.chunkX == chunkX && it.chunkZ == chunkZ } ?: return

        event.isCancelled = true
        openDirectory(event.player, port, 0)
    }

    /**
     * 港口名录
     */
    private fun openDirectory(player: Player, port: Port, requestedPage: Int) {
        val ports = Ports.ports.values.sortedBy { it.name }
        val pages = maxOf(1, (ports.size + PORTS_PER_PAGE - 1) / PORTS_PER_PAGE)
        val page = requestedPage.coerceIn(0, pages - 1)

        val holder = Holder(player.uniqueId, Screen.DIRECTORY, port, page)
        val inventory = Bukkit.createInventory(holder, 54, Component.text("港口名录 · ${page + 1}/${pages}"))
        holder.inv = inventory

        for ( i in 45 until 54 ) {
            inventory.setItem(i, filler())
        }

        for ( slot in 0 until PORTS_PER_PAGE ) {
            val index = page * PORTS_PER_PAGE + slot
            if ( index >= ports.size ) {
                break
            }
            inventory.setItem(slot, portItem(player, ports[index]))
        }

        if ( ports.isEmpty() ) {
            inventory.setItem(22, item(Material.PAPER, Component.text("暂无港口", NamedTextColor.YELLOW), listOf(line("请管理员先创建港口"))))
        }

        if ( page > 0 ) {
            inventory.setItem(45, item(Material.ARROW, Component.text("上一页", NamedTextColor.YELLOW)))
        }
        if ( page + 1 < pages ) {
            inventory.setItem(53, item(Material.ARROW, Component.text("下一页", NamedTextColor.YELLOW)))
        }

        if ( canManage(player, port) ) {
            inventory.setItem(49, item(
                Material.LECTERN,
                Component.text("港口权限设置", NamedTextColor.GOLD),
                listOf(
                    line("港口：${port.name}"),
                    line("设置中立国家是否可进入"),
                    line("或关闭港口，禁止所有外来者")
                )
            ))
        }
        else {
            inventory.setItem(49, item(
                Material.BARRIER,
                Component.text("无法管理该港口", NamedTextColor.RED),
                listOf(
                    line("港口：${port.name}"),
                    line(manageDeniedReason(player, port))
                )
            ))
        }

        inventory.setItem(50, item(Material.BARRIER, Component.text("关闭", NamedTextColor.RED)))

        player.openInventory(inventory)
    }

    private fun portItem(player: Player, port: Port): ItemStack {
        val owner = Ports.getPortOwner(port)
        val color = when {
            port.isPublic || owner === null -> NamedTextColor.WHITE
            else -> when ( Nodes.getRelationshipOfPlayerToTown(player, owner) ) {
                DiplomaticRelationship.TOWN -> NamedTextColor.GREEN
                DiplomaticRelationship.NATION,
                DiplomaticRelationship.ALLY -> NamedTextColor.AQUA
                DiplomaticRelationship.NEUTRAL -> NamedTextColor.YELLOW
                DiplomaticRelationship.ENEMY -> NamedTextColor.RED
            }
        }

        val groups = port.groups.mapNotNull { Ports.portGroups.getOrNull(it)?.name }
        val spawn = if ( port.spawnX !== null && port.spawnY !== null && port.spawnZ !== null ) {
            "(${port.spawnX}, ${port.spawnY}, ${port.spawnZ})"
        } else {
            "默认（港口附近随机）"
        }

        val lore = arrayListOf(
            line("坐标：${port.locX}, ${port.locZ}"),
            line("分组：" + if ( groups.isEmpty() ) "无" else groups.joinToString("、")),
            line("归属：" + when {
                port.isPublic -> "公共港口"
                owner === null -> "无主"
                else -> owner.name
            }),
            line("传送落点：${spawn}")
        )

        if ( !port.isPublic ) {
            lore.add(line("状态：" + if ( port.closedToAll ) "已对所有外来者关闭" else "开放"))
        }

        return item(Material.OAK_BOAT, Component.text(port.name, color), lore)
    }

    /**
     * 港口权限设置
     */
    private fun openAccess(player: Player, port: Port, requestedPage: Int) {
        if ( !canManage(player, port) ) {
            return
        }

        val nations = Nodes.getNationNames().sorted()
        val pages = maxOf(1, (nations.size + NATIONS_PER_PAGE - 1) / NATIONS_PER_PAGE)
        val page = requestedPage.coerceIn(0, pages - 1)

        val holder = Holder(player.uniqueId, Screen.ACCESS, port, page)
        val inventory = Bukkit.createInventory(holder, 54, Component.text("港口权限 · ${port.name}"))
        holder.inv = inventory

        for ( i in 0 until 54 ) {
            inventory.setItem(i, filler())
        }

        val owner = Ports.getPortOwner(port)
        val ownerNationUuid = owner?.nation?.uuid

        inventory.setItem(4, item(
            Material.PAPER,
            Component.text("港口：${port.name}", NamedTextColor.GOLD),
            listOf(
                line("归属：" + (owner?.name ?: "无主")),
                line("本镇/同国始终可以进入"),
                line("敌对势力始终禁止进入")
            )
        ))

        for ( slot in 0 until NATIONS_PER_PAGE ) {
            val index = page * NATIONS_PER_PAGE + slot
            if ( index >= nations.size ) {
                break
            }

            val nationName = nations[index]
            val nation = Nodes.getNationFromName(nationName) ?: continue
            val isOwnNation = ownerNationUuid !== null && ownerNationUuid == nation.uuid
            val denied = port.deniedNations.contains(nation.uuid)

            val material: Material
            val nameColor: NamedTextColor
            val lore = arrayListOf<Component>()

            if ( isOwnNation ) {
                material = Material.GRAY_DYE
                nameColor = NamedTextColor.GRAY
                lore.add(line("本国（始终开放）"))
            }
            else if ( denied ) {
                material = Material.RED_DYE
                nameColor = NamedTextColor.RED
                lore.add(line("状态：已对该国关闭"))
                lore.add(line("点击重新开放"))
            }
            else {
                material = Material.LIME_DYE
                nameColor = NamedTextColor.GREEN
                lore.add(line("状态：开放"))
                lore.add(line("点击对该国关闭"))
            }

            if ( port.closedToAll && !isOwnNation ) {
                lore.add(line("港口当前已对所有外来者关闭"))
            }

            inventory.setItem(9 + slot, item(material, Component.text(nationName, nameColor), lore))
        }

        if ( nations.isEmpty() ) {
            inventory.setItem(22, item(Material.PAPER, Component.text("暂无国家", NamedTextColor.YELLOW)))
        }

        if ( page > 0 ) {
            inventory.setItem(45, item(Material.ARROW, Component.text("上一页", NamedTextColor.YELLOW)))
        }
        if ( page + 1 < pages ) {
            inventory.setItem(53, item(Material.ARROW, Component.text("下一页", NamedTextColor.YELLOW)))
        }

        inventory.setItem(48, item(Material.ARROW, Component.text("返回港口名录", NamedTextColor.YELLOW)))
        inventory.setItem(50, item(Material.BARRIER, Component.text("关闭", NamedTextColor.RED)))

        if ( port.closedToAll ) {
            inventory.setItem(49, item(
                Material.RED_CONCRETE,
                Component.text("港口状态：已关闭", NamedTextColor.RED),
                listOf(
                    line("所有外来者禁止进入"),
                    line("点击重新开放给盟友与中立国家")
                )
            ))
        }
        else {
            inventory.setItem(49, item(
                Material.LIME_CONCRETE,
                Component.text("港口状态：开放", NamedTextColor.GREEN),
                listOf(
                    line("盟友与中立国家可以进入"),
                    line("点击关闭港口，禁止所有外来者")
                )
            ))
        }

        player.openInventory(inventory)
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onClick(event: InventoryClickEvent) {
        val holder = event.view.topInventory.holder as? Holder ?: return
        event.isCancelled = true

        val player = event.whoClicked as? Player ?: return
        if ( holder.playerId != player.uniqueId ) {
            player.closeInventory()
            return
        }

        if ( event.click != ClickType.LEFT && event.click != ClickType.RIGHT ) {
            return
        }

        val slot = event.rawSlot
        if ( slot < 0 || slot >= 54 ) {
            return
        }

        when ( holder.screen ) {
            Screen.DIRECTORY -> onClickDirectory(player, holder, slot)
            Screen.ACCESS -> onClickAccess(player, holder, slot)
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onDrag(event: InventoryDragEvent) {
        if ( event.view.topInventory.holder is Holder ) {
            event.isCancelled = true
        }
    }

    private fun onClickDirectory(player: Player, holder: Holder, slot: Int) {
        val ports = Ports.ports.values.sortedBy { it.name }
        val pages = maxOf(1, (ports.size + PORTS_PER_PAGE - 1) / PORTS_PER_PAGE)
        val page = holder.page

        when {
            slot == 45 && page > 0 -> navigate(player) {
                openDirectory(player, holder.port, page - 1)
            }

            slot == 53 && page + 1 < pages -> navigate(player) {
                openDirectory(player, holder.port, page + 1)
            }

            slot == 49 -> {
                if ( !canManage(player, holder.port) ) {
                    return
                }
                navigate(player) {
                    openAccess(player, holder.port, 0)
                }
            }

            slot == 50 -> player.closeInventory()
        }
    }

    private fun onClickAccess(player: Player, holder: Holder, slot: Int) {
        val port = holder.port
        if ( !canManage(player, port) ) {
            player.closeInventory()
            return
        }

        val nations = Nodes.getNationNames().sorted()
        val pages = maxOf(1, (nations.size + NATIONS_PER_PAGE - 1) / NATIONS_PER_PAGE)
        val page = holder.page

        when {
            slot in 9..44 -> {
                val index = page * NATIONS_PER_PAGE + (slot - 9)
                if ( index >= nations.size ) {
                    return
                }

                val nation = Nodes.getNationFromName(nations[index]) ?: return
                val owner = Ports.getPortOwner(port)
                val isOwnNation = owner?.nation?.uuid == nation.uuid
                if ( isOwnNation ) {
                    return
                }

                val denied = port.deniedNations.contains(nation.uuid)
                Ports.setNationDenied(port, nation.uuid, !denied)

                navigate(player) {
                    openAccess(player, port, page)
                }
            }

            slot == 45 && page > 0 -> navigate(player) {
                openAccess(player, port, page - 1)
            }

            slot == 53 && page + 1 < pages -> navigate(player) {
                openAccess(player, port, page + 1)
            }

            slot == 48 -> navigate(player) {
                openDirectory(player, port, 0)
            }

            slot == 49 -> {
                Ports.setPortClosed(port, !port.closedToAll)
                navigate(player) {
                    openAccess(player, port, page)
                }
            }

            slot == 50 -> player.closeInventory()
        }
    }

    private fun canManage(player: Player, port: Port): Boolean {
        if ( port.isPublic ) {
            return false
        }
        return playerHasPortModifyPermission(player, port)
    }

    private fun manageDeniedReason(player: Player, port: Port): String {
        if ( port.isPublic ) {
            return "公共港口没有归属，无法设置权限"
        }
        val owner = Ports.getPortOwner(port)
        if ( owner === null ) {
            return "该港口当前没有归属城镇"
        }
        return "需要是 ${owner.name} 的镇长或官员"
    }

    private fun navigate(player: Player, action: () -> Unit) {
        Bukkit.getScheduler().runTask(plugin, object: Runnable {
            override fun run() {
                if ( player.isOnline ) {
                    action()
                }
            }
        })
    }

    private fun line(text: String): Component {
        return Component.text(text, NamedTextColor.GRAY)
            .decoration(TextDecoration.ITALIC, false)
    }

    private fun filler(): ItemStack {
        return item(Material.GRAY_STAINED_GLASS_PANE, Component.text(" "))
    }

    private fun item(material: Material, name: Component, lore: List<Component> = emptyList()): ItemStack {
        val stack = ItemStack(material)
        val meta = stack.itemMeta ?: return stack
        meta.displayName(name.decoration(TextDecoration.ITALIC, false))
        if ( lore.isNotEmpty() ) {
            meta.lore(lore)
        }
        stack.itemMeta = meta
        return stack
    }
}
