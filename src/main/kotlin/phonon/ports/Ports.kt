/**
 * Ports system
 * 
 * Note: theres multithreaded read to save ports state with
 * non concurrent/synchronized HashMap. Other thread only reads
 * to save state, no structural change to HashMap, so mostly ok
 * but may potentially cause mismatched save
 */

package phonon.ports

import java.io.File
import java.io.FileReader
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import java.nio.ByteBuffer
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.channels.AsynchronousFileChannel
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.Location
import org.bukkit.ChatColor
import org.bukkit.Material
import org.bukkit.plugin.Plugin
import org.bukkit.entity.Boat
import org.bukkit.entity.Entity
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.entity.Player

import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent

import org.bukkit.scheduler.BukkitTask
import org.bukkit.scheduler.BukkitRunnable
import phonon.bnodes.Nodes
import phonon.bnodes.constants.DiplomaticRelationship
import phonon.bnodes.objects.Coord
import phonon.bnodes.objects.MapMarkerOwnerProvider
import phonon.bnodes.objects.Town


/**
 * Chunk coordinate
 */
data class ChunkCoord(
    val x: Int,
    val z: Int
) {
    // bernstein djb2 hash using magic number 33:
    // hash = 33 * x + z
    override public fun hashCode(): Int {
        return ((this.x shl 5) + this.x) + z
    }

    companion object {
        fun fromBlockCoords(x: Int, z: Int): ChunkCoord = ChunkCoord(Math.floorDiv(x, 16), Math.floorDiv(z, 16))
    }
}

/**
 * Player warpable port
 */
public data class Port(
    val name: String,
    val locX: Int,
    val locZ: Int,
    val maxWarpDistance: Double,
    val protectDistance: Int,
    val warpTime: Double,
    val groups: List<Int>,    // indices of group port belongs to
    val isPublic: Boolean,
    val costMaterial: Material,
    var costAlly: Int,
    var costNeutral: Int,
    var costEnemy: Int,
    val deniedNations: HashSet<UUID> = hashSetOf(), // 被禁止使用该港口的国家 uuid
    val isCreated: Boolean = false,                 // 是否为游戏内指令创建（非 ports.yml）
    var spawnX: Int? = null,                        // 固定传送落点
    var spawnY: Int? = null,
    var spawnZ: Int? = null,
    var closedToAll: Boolean = false                // 对所有外来者关闭
) {
    val chunkX = Math.floorDiv(locX, 16)
    val chunkZ = Math.floorDiv(locZ, 16)

    val warpXMin = locX - maxWarpDistance
    val warpXMax = locX + maxWarpDistance
    val warpZMin = locZ - maxWarpDistance
    val warpZMax = locZ + maxWarpDistance

    val protectXMin = locX - protectDistance
    val protectXMax = locX + protectDistance
    val protectZMin = locZ - protectDistance
    val protectZMax = locZ + protectDistance
}

public class PortSaveState(
    val name: String,
    val costs: IntArray,                     // [ally, neutral, enemy]
    val deniedNations: List<String>? = null, // 禁止使用该港口的国家 uuid
    val x: Int? = null,                      // 仅运行时创建的港口有定义
    val z: Int? = null,
    val groups: List<String>? = null,
    @SerializedName("public")
    val isPublic: Boolean = false,
    val spawnX: Int? = null,
    val spawnY: Int? = null,
    val spawnZ: Int? = null,
    val closedToAll: Boolean = false
)

public class SavedPorts(
    val ports: List<PortSaveState>
)

public val PORT_ACCESS_GROUPS: List<String> = listOf(
    "ally",
    "neutral",
    "enemy"
)

/**
 * Group of ports
 */
public data class PortGroup(
    val name: String,
    val ports: MutableList<String>
)

internal fun playerHasPortModifyPermission(player: Player, port: Port): Boolean {
    if ( player.isOp() ) {
        return true
    }

    // check if player is in town and is an officer
    val town = Nodes.getTownFromPlayer(player)
    val owner = Ports.getPortOwner(port)
    if ( town !== null && owner !== null && Nodes.playerIsOfficer(town, player) && town.uuid == owner.uuid ) {
        return true
    }

    return false
}

public val PORT_COMMANDS: List<String> = listOf(
    "help",
    "list",
    "info",
    "deny",
    "undeny",
    "fee",
    "warp"
)

public val PORT_ADMIN_COMMANDS: List<String> = listOf(
    "help",
    "reload",
    "create",
    "setspawn",
    "createbeacon",
    "removebeacon"
)

public object PortCommand: CommandExecutor, TabCompleter {

    override fun onCommand(sender: CommandSender, cmd: Command, commandLabel: String, args: Array<String>): Boolean {
        // no args, print help
        if ( args.size == 0 ) {
            PortCommand.printHelp(sender)
            return true
        }

        // parse subcommand
        val arg = args[0].lowercase()
        when ( arg ) {
            "help" -> printHelp(sender)
            "list" -> list(sender)
            "info" -> info(sender, args)
            "deny" -> deny(sender, args)
            "undeny" -> undeny(sender, args)
            "fee" -> fee(sender, args)
            "warp" -> doWarp(sender, args)
            else -> {
                Message.error(sender, "无效的港口指令")
            }
        }

        return true
    }

    override fun onTabComplete(sender: CommandSender, command: Command, alias: String, args: Array<String>): List<String> {
        if ( args.size == 1 ) {
            return filterByStart(PORT_COMMANDS, args[0])
        }
        // match each subcommand format
        else if ( args.size > 1 ) {
            // handle specific subcommands
            when ( args[0].lowercase() ) {
                "info" -> {
                    if ( args.size == 2 ) {
                        return filterByStart(Ports.portNames, args[1])
                    }
                }

                "fee" -> {
                    if ( args.size == 2 ) {
                        return filterByStart(Ports.portNames, args[1])
                    }
                    else if ( args.size == 3 ) {
                        return filterByStart(PORT_ACCESS_GROUPS, args[2])
                    }
                }

                "deny", "undeny" -> {
                    if ( args.size == 2 ) {
                        return filterByStart(Ports.portNames, args[1])
                    }
                    else if ( args.size == 3 ) {
                        return filterByStart(Nodes.getNationNames(), args[2])
                    }
                }

                "warp" -> {
                    if ( args.size == 2 ) {
                        return filterByStart(Ports.portNames, args[1])
                    }
                    else if ( args.size == 3 ) {
                        return listOf("confirm")
                    }
                }
            }
        }
        
        return listOf()
    }

    private fun printHelp(sender: CommandSender) {
        Message.print(sender, "${ChatColor.AQUA}${ChatColor.BOLD}[Ports] 港口插件")
        Message.print(sender, "${ChatColor.AQUA}/port help${ChatColor.WHITE}：显示帮助")
        Message.print(sender, "${ChatColor.AQUA}/port list${ChatColor.WHITE}：列出所有港口")
        Message.print(sender, "${ChatColor.AQUA}/port info${ChatColor.WHITE}：查看港口详情")
        Message.print(sender, "${ChatColor.AQUA}/port deny${ChatColor.WHITE}：对指定国家关闭港口")
        Message.print(sender, "${ChatColor.AQUA}/port undeny${ChatColor.WHITE}：对指定国家重新开放港口")
        Message.print(sender, "${ChatColor.AQUA}/port fee${ChatColor.WHITE}：设置港口传送费用")
        Message.print(sender, "${ChatColor.AQUA}/port warp${ChatColor.WHITE}：传送到港口")
        return
    }

    /**
     * Print list of all ports
     */
    private fun list(sender: CommandSender) {
        Message.print(sender, "${ChatColor.AQUA}${ChatColor.BOLD}港口分组列表：")
        for ( group in Ports.portGroups ) {
            Message.print(sender, "${ChatColor.AQUA}${group.name}：")
            for ( portName in group.ports ) {
                val port = Ports.ports.get(portName)
                if ( port !== null ) {
                    if ( port.isPublic ) {
                        Message.print(sender, "- ${ChatColor.AQUA}${portName} （公共）")
                    }
                    else {
                        Message.print(sender, "- ${ChatColor.AQUA}${portName} ${ChatColor.BOLD}（有主）")
                    }
                }
            }
        }
        Message.print(sender, "${ChatColor.DARK_AQUA}使用 \"/port info [名称]\" 查看详情")
    }

    /**
     * Print port info
     */
    private fun info(sender: CommandSender, args: Array<String>) {
        if ( args.size < 2 ) {
            Message.error(sender, "用法：/port info [港口]")
            return
        }

        val portName = args[1].lowercase()
        val port = Ports.ports.get(portName)
        if ( port !== null ) {
            Message.print(sender, "${ChatColor.AQUA}${ChatColor.BOLD}港口 ${port.name}：")
            Message.print(sender, "${ChatColor.AQUA}- 坐标 (x,z)：(${port.locX}, ${port.locZ})")
            Message.print(sender, "${ChatColor.AQUA}- 分组：")
            for ( groupIndex in port.groups ) {
                val group = Ports.portGroups.getOrNull(groupIndex)
                if ( group !== null ) {
                    Message.print(sender, "${ChatColor.AQUA}  - ${group.name}")
                }
            }

            val spawnText = if ( port.spawnX !== null && port.spawnY !== null && port.spawnZ !== null ) {
                "(${port.spawnX}, ${port.spawnY}, ${port.spawnZ})"
            } else {
                "默认（港口附近随机）"
            }
            Message.print(sender, "${ChatColor.AQUA}- 传送落点：${ChatColor.WHITE}${spawnText}")

            if ( port.isPublic ) {
                Message.print(sender, "${ChatColor.AQUA}- 公共港口")
            }
            else {
                // get owner and print costs
                val owner = Ports.getPortOwner(port)
                val ownerName = if ( owner !== null ) {
                    owner.name
                } else {
                    "${ChatColor.GRAY}无"
                }
                Message.print(sender, "${ChatColor.AQUA}- 归属：${ownerName}")
                Message.print(sender, "${ChatColor.AQUA}- 通行规则：${ChatColor.WHITE}本镇/同国/盟友/中立可通行，敌对国家禁止")

                val deniedNames = port.deniedNations.mapNotNull { uuid -> Nodes.getNationFromUUID(uuid)?.name }
                val deniedText = if ( deniedNames.isEmpty() ) "无" else deniedNames.joinToString("、")
                Message.print(sender, "${ChatColor.AQUA}- 禁止国家：${ChatColor.WHITE}${deniedText}")
                Message.print(sender, "${ChatColor.AQUA}- 费用：${ChatColor.WHITE}盟友 ${port.costAlly}，中立 ${port.costNeutral}，敌对 ${port.costEnemy} ${port.costMaterial}")
            }
        }
    }

    /**
     * 关闭港口对指定国家开放
     */
    private fun deny(sender: CommandSender, args: Array<String>) {
        setNationDenied(sender, args, true)
    }

    /**
     * 重新开放港口给指定国家
     */
    private fun undeny(sender: CommandSender, args: Array<String>) {
        setNationDenied(sender, args, false)
    }

    private fun setNationDenied(sender: CommandSender, args: Array<String>, denied: Boolean) {
        val usage = if ( denied ) "用法：/port deny [港口] [国家]" else "用法：/port undeny [港口] [国家]"
        if ( args.size < 3 ) {
            Message.error(sender, usage)
            return
        }

        val player = if ( sender is Player ) sender else null
        if ( player === null ) {
            return
        }

        val port = Ports.ports.get(args[1].lowercase())
        if ( port === null ) {
            Message.error(sender, "无效的港口名称：${args[1]}")
            return
        }

        if ( port.isPublic ) {
            Message.error(sender, "该港口是公共港口，无法设置")
            return
        }

        if ( !playerHasPortModifyPermission(player, port) ) {
            Message.error(sender, "你没有港口 ${args[1]} 的管理权限：需要是该港口所属城镇的镇长或官员")
            return
        }

        val nation = Nodes.getNationNames()
            .firstOrNull { it.equals(args[2], ignoreCase = true) }
            ?.let { Nodes.getNationFromName(it) }
        if ( nation === null ) {
            Message.error(sender, "无效的国家名称：${args[2]}")
            return
        }

        val changed = Ports.setNationDenied(port, nation.uuid, denied)
        if ( changed ) {
            if ( denied ) {
                Message.print(sender, "港口 ${args[1]}：已对 ${nation.name} ${ChatColor.RED}关闭")
            } else {
                Message.print(sender, "港口 ${args[1]}：已对 ${nation.name} ${ChatColor.GREEN}开放")
            }
        }
        else {
            if ( denied ) {
                Message.print(sender, "港口 ${args[1]} 已经对 ${nation.name} 关闭")
            } else {
                Message.print(sender, "港口 ${args[1]} 已经对 ${nation.name} 开放")
            }
        }
    }

    /**
     * Set port warp fee
     */
    private fun fee(sender: CommandSender, args: Array<String>) {
        if ( args.size < 4 ) {
            Message.error(sender, "用法：/port fee [港口] [对象] [金额]")
            Message.error(sender, "对象可选：ally、neutral、enemy")
            return
        }

        val portName = args[1].lowercase()
        val group = args[2].lowercase()
        val fee = args[3].toInt().coerceIn(0, Ports.maxCost)

        val player = if ( sender is Player ) sender else null
        if ( player === null ) {
            return
        }

        val port = Ports.ports.get(portName)
        if ( port === null ) {
            Message.error(sender, "无效的港口名称：${args[1]}")
            return
        }

        if ( port.isPublic ) {
            Message.error(sender, "该港口是公共港口，无法设置")
            return
        }

        if ( !PORT_ACCESS_GROUPS.contains(group) ) {
            Message.error(sender, "无效的对象 ${group}，可选：${PORT_ACCESS_GROUPS}")
            return
        }
        
        if ( !playerHasPortModifyPermission(player, port) ) {
            Message.error(sender, "你没有港口 ${args[1]} 的管理权限：需要是该港口所属城镇的镇长或官员")
            return
        }

        Ports.setPortCost(port, group, fee)
        Message.print(sender, "港口 ${args[1]}：${group} 的传送费用已设为 ${fee}")
    }

    /**
     * Initiate port warp
     */
    private fun doWarp(sender: CommandSender, args: Array<String>) {
        val player = if ( sender is Player ) sender else null
        if ( player === null ) {
            Message.error(sender, "该指令只能由游戏内玩家使用")
            return
        }

        if ( args.size < 2 ) {
            Message.error(sender, "用法：/port warp [目的地]")
            return
        }

        val portName = args[1].lowercase()
        val confirmation = args.getOrNull(2)?.lowercase() == "confirm"

        Ports.doWarp(player, portName, confirmation)
    }
}


/**
 * Admin commands
 */
public object PortAdminCommand: CommandExecutor, TabCompleter {

    override fun onCommand(sender: CommandSender, cmd: Command, commandLabel: String, args: Array<String>): Boolean {
        // no args, print help
        if ( args.size == 0 ) {
            PortAdminCommand.printHelp(sender)
            return true
        }

        // parse subcommand
        val arg = args[0].lowercase()
        when ( arg ) {
            "help" -> printHelp(sender)
            "reload" -> reload(sender)
            "create" -> create(sender, args)
            "setspawn" -> setspawn(sender, args)
            "createbeacon" -> createbeacon(sender)
            "removebeacon" -> removebeacon(sender)
            else -> {
                Message.error(sender, "无效的港口管理指令")
            }
        }

        return true
    }

    override fun onTabComplete(sender: CommandSender, command: Command, alias: String, args: Array<String>): List<String> {
        if ( args.size == 1 ) {
            return filterByStart(PORT_ADMIN_COMMANDS, args[0])
        }

        if ( args[0].equals("create", ignoreCase = true) && args.size == 3 ) {
            return filterByStart(Ports.portGroups.map { it.name }, args[2])
        }

        if ( args[0].equals("setspawn", ignoreCase = true) && args.size == 2 ) {
            return filterByStart(Ports.portNames, args[1])
        }

        return listOf()
    }

    private fun printHelp(sender: CommandSender) {
        Message.print(sender, "${ChatColor.AQUA}${ChatColor.BOLD}[Ports] 港口插件")
        Message.print(sender, "${ChatColor.AQUA}/portadmin help${ChatColor.WHITE}：显示帮助")
        Message.print(sender, "${ChatColor.AQUA}/portadmin reload${ChatColor.WHITE}：重载配置（管理员）")
        Message.print(sender, "${ChatColor.AQUA}/portadmin create [名称] [分组]${ChatColor.WHITE}：在当前位置创建港口")
        Message.print(sender, "${ChatColor.AQUA}/portadmin setspawn [名称] [x] [y] [z]${ChatColor.WHITE}：设置港口传送落点")
        Message.print(sender, "${ChatColor.AQUA}/portadmin createbeacon${ChatColor.WHITE}：生成港口信标")
        Message.print(sender, "${ChatColor.AQUA}/portadmin removebeacon${ChatColor.WHITE}：移除港口信标")
        return
    }

    /**
     * Create a port at the player's current position.
     * The port belongs to the town that owns the current chunk.
     */
    private fun create(sender: CommandSender, args: Array<String>) {
        val player = sender as? Player
        if ( player === null ) {
            Message.error(sender, "该指令只能由游戏内玩家使用")
            return
        }

        if ( Ports.portGroups.isEmpty() ) {
            Message.error(sender, "ports.yml 中没有配置任何港口分组")
            return
        }

        val locX = player.location.blockX
        val locZ = player.location.blockZ
        val chunkX = Math.floorDiv(locX, 16)
        val chunkZ = Math.floorDiv(locZ, 16)

        // 港口归属：所在区块的领地城镇（战时优先占领者）
        val territory = Nodes.getTerritoryFromChunkCoords(chunkX, chunkZ)
        val owner = territory?.occupier ?: territory?.town
        if ( owner === null ) {
            Message.error(sender, "你所在的区块不属于任何城镇")
            return
        }

        // 同一区块只允许一个港口
        if ( Ports.ports.values.any { it.chunkX == chunkX && it.chunkZ == chunkZ } ) {
            Message.error(sender, "该区块已经有一个港口了")
            return
        }

        val name = (args.getOrNull(1) ?: "port_${locX}_${locZ}").lowercase()
        if ( !name.matches(Regex("[a-z0-9_-]+")) ) {
            Message.error(sender, "无效的港口名称：只能使用 a-z、0-9、_ 和 -")
            return
        }
        if ( Ports.ports.containsKey(name) ) {
            Message.error(sender, "港口 ${name} 已存在")
            return
        }

        val groupName = args.getOrNull(2)
        val groupIndex = if ( groupName === null ) {
            0
        } else {
            Ports.portGroups.indexOfFirst { it.name.equals(groupName, ignoreCase = true) }
        }
        if ( groupIndex < 0 ) {
            Message.error(sender, "无效的港口分组：${groupName}")
            return
        }

        val port = Port(
            name,
            locX,
            locZ,
            Ports.maxDistanceFromPortToWarp,
            Ports.protectDistance,
            Ports.baseWarpTime,
            listOf(groupIndex),
            false,
            Ports.defaultCostMaterial,
            Ports.defaultCostAlly,
            Ports.defaultCostNeutral,
            Ports.defaultCostEnemy,
            hashSetOf(),
            true
        )

        Ports.registerCreatedPort(port)

        Message.print(sender, "已在 ${owner.name} 的 (${locX}, ${locZ}) 创建港口 ${ChatColor.AQUA}${name}")
        Message.print(sender, "使用 ${ChatColor.AQUA}/port info ${name}${ChatColor.WHITE} 查看详情")
    }

    /**
     * 设置港口的固定传送落点，坐标必须位于港口所在区块内
     */
    private fun setspawn(sender: CommandSender, args: Array<String>) {
        if ( args.size < 3 ) {
            Message.error(sender, "用法：/portadmin setspawn [港口] [x] [y] [z]（也支持 x,y,z）")
            return
        }

        val port = Ports.ports.get(args[1].lowercase())
        if ( port === null ) {
            Message.error(sender, "无效的港口名称：${args[1]}")
            return
        }

        val coords = parseCoordinates(args)
        if ( coords === null ) {
            Message.error(sender, "坐标格式错误，用法：/portadmin setspawn [港口] [x] [y] [z]（也支持 x,y,z）")
            return
        }
        val (x, y, z) = coords

        val chunkX = Math.floorDiv(port.locX, 16)
        val chunkZ = Math.floorDiv(port.locZ, 16)
        if ( Math.floorDiv(x, 16) != chunkX || Math.floorDiv(z, 16) != chunkZ ) {
            Message.error(sender, "坐标必须位于港口 ${port.name} 所在的区块内（区块 ${chunkX}, ${chunkZ}）")
            return
        }

        val world = Bukkit.getWorlds().firstOrNull()
        if ( world !== null && (y < world.minHeight || y >= world.maxHeight) ) {
            Message.error(sender, "Y 坐标超出世界范围（${world.minHeight} ~ ${world.maxHeight - 1}）")
            return
        }

        Ports.setPortSpawn(port, x, y, z)
        Message.print(sender, "港口 ${port.name} 的传送落点已设为 (${x}, ${y}, ${z})")
    }

    private fun parseCoordinates(args: Array<String>): Triple<Int, Int, Int>? {
        if ( args.size == 5 ) {
            val x = args[2].toIntOrNull() ?: return null
            val y = args[3].toIntOrNull() ?: return null
            val z = args[4].toIntOrNull() ?: return null
            return Triple(x, y, z)
        }

        if ( args.size == 3 ) {
            val parts = args[2].split(",")
            if ( parts.size == 3 ) {
                val x = parts[0].trim().toIntOrNull() ?: return null
                val y = parts[1].trim().toIntOrNull() ?: return null
                val z = parts[2].trim().toIntOrNull() ?: return null
                return Triple(x, y, z)
            }
        }

        return null
    }

    /**
     * Reload plugin config (op only)
     */
    private fun reload(sender: CommandSender) {
        Ports.reload()
        Message.print(sender, "[Ports] 已重载配置")
    }
    
    /**
     * Create block beacon at port locations
     */
    private fun createbeacon(sender: CommandSender) {
        Ports.createBeacons()
        Message.print(sender, "[Ports] 已生成港口信标")
    }

    /**
     * Remove block beacon at port locations
     */
    private fun removebeacon(sender: CommandSender) {
        Ports.removeBeacons()
        Message.print(sender, "[Ports] 已移除港口信标")
    }
}


/**
 * Protect ports from damage
 */
public class PortsProtectionListener: Listener {

    /**
     * prevent breaking blocks near port
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onBlockBreak(event: BlockBreakEvent) {
        // op bypass
        val player = event.player
        if ( player.isOp() ) {
            return
        }
        
        val block = event.block
        val chunk = block.chunk
        val port = Ports.chunkToPort.get(ChunkCoord(chunk.x, chunk.z))
        if ( port === null ) {
            return
        }

        if ( block.x < port.protectXMin || block.x > port.protectXMax || block.z < port.protectZMin || block.z > port.protectZMax ) {
            return
        }

        Message.error(player, "不能破坏港口周围 ${Ports.protectDistance} 格内的方块")
        event.setCancelled(true)
    }

    /**
     * prevent breaking blocks near port
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onBlockPlace(event: BlockPlaceEvent) {
        // op bypass
        val player = event.player
        if ( player.isOp() ) {
            return
        }
        
        val block = event.block
        val chunk = block.chunk
        val port = Ports.chunkToPort.get(ChunkCoord(chunk.x, chunk.z))
        if ( port === null ) {
            return
        }

        if ( block.x < port.protectXMin || block.x > port.protectXMax || block.z < port.protectZMin || block.z > port.protectZMax ) {
            return
        }

        Message.error(player, "不能在港口周围 ${Ports.protectDistance} 格内放置方块")
        event.setCancelled(true)
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onPlayerBucketEmpty(event: PlayerBucketEmptyEvent) {
        // op bypass
        val player = event.player
        if ( player.isOp() ) {
            return
        }

        val block = event.getBlockClicked().getRelative(event.getBlockFace())
        val chunk = block.chunk
        val port = Ports.chunkToPort.get(ChunkCoord(chunk.x, chunk.z))
        if ( port === null ) {
            return
        }

        if ( block.x < port.protectXMin || block.x > port.protectXMax || block.z < port.protectZMin || block.z > port.protectZMax ) {
            return
        }

        Message.error(player, "不能在港口周围 ${Ports.protectDistance} 格内放置方块")
        event.setCancelled(true)
    }

    /**
     * Disable pistons
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onPistonExtend(event: BlockPistonExtendEvent) {
        val block = event.block
        val chunk = block.chunk
        val port = Ports.chunkToPort.get(ChunkCoord(chunk.x, chunk.z))
        if ( port === null ) {
            return
        }

        if ( block.x < port.protectXMin || block.x > port.protectXMax || block.z < port.protectZMin || block.z > port.protectZMax ) {
            return
        }

        event.setCancelled(true)
    }

    /**
     * Disable pistons
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onPistonRetract(event: BlockPistonRetractEvent) {
        val block = event.block
        val chunk = block.chunk
        val port = Ports.chunkToPort.get(ChunkCoord(chunk.x, chunk.z))
        if ( port === null ) {
            return
        }

        if ( block.x < port.protectXMin || block.x > port.protectXMax || block.z < port.protectZMin || block.z > port.protectZMax ) {
            return
        }

        event.setCancelled(true)
    }

    /**
     * Shitty handler, just check if exploding block inside range
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onEntityExplode(event: EntityExplodeEvent) {
        val exploded = event.getEntity().location
        val chunk = exploded.chunk
        val port = Ports.chunkToPort.get(ChunkCoord(chunk.x, chunk.z))
        if ( port === null ) {
            return
        }

        if ( exploded.x < port.protectXMin || exploded.x > port.protectXMax || exploded.z < port.protectZMin || exploded.z > port.protectZMax ) {
            return
        }

        event.setCancelled(true)
    }

    /**
     * Shitty handler, just check if exploding block inside range
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public fun onBlockExplode(event: BlockExplodeEvent) {
        val exploded = event.getBlock()
        val chunk = exploded.chunk
        val port = Ports.chunkToPort.get(ChunkCoord(chunk.x, chunk.z))
        if ( port === null ) {
            return
        }

        if ( exploded.x < port.protectXMin || exploded.x > port.protectXMax || exploded.z < port.protectZMin || exploded.z > port.protectZMax ) {
            return
        }

        event.setCancelled(true)
    }
}

/*
 * Main manager + implement bukkit plugin interface
 */
public object Ports {
    // default constants
    public val BASE_WARP_TIME: Double = 5.0

    // ==============================
    // config
    // ==============================
    // sea level
    public var seaLevel: Double = 40.0

    // how close to port player needs to be
    public var maxDistanceFromPortToWarp: Double = 8.0
    public var maxDistanceFromPortToWarpSquared: Double = 49.0

    // time to warp to a port in seconds
    public var baseWarpTime: Double = BASE_WARP_TIME * 20.0

    // allow port warp without a boat
    public var allowWarpWithoutBoat: Boolean = false
    
    // protect port blocks in distance around center
    public var protectDistance: Int = 6

    // default flags for letting groups warp to port
    // default material and fee cost
    public var defaultCostMaterial: Material = Material.GOLD_INGOT
    public var defaultCostAlly: Int = 0
    public var defaultCostNeutral: Int = 1
    public var defaultCostEnemy: Int = 3

    // max fee players can set for warp
    public var maxCost: Int = 64

    // port warp beacon indicator
    public var beaconPillarMaterial: Material = Material.BEDROCK
    public var beaconPillarHeight: Int = 30
    public var beaconPillarStartY: Int = 30
    public var beaconLightMaterial: Material = Material.BEACON
    public var beaconLightHeight: Int = 1

    // ticks period to check if save required
    public var checkSavePeriod: Long = 1200L

    // save path
    public var dirSave: Path = Paths.get("plugins", "ports")
    public var pathSave: Path = dirSave.resolve("save.json")

    // dynmap path
    public var pathDynmap: Path = Paths.get("plugins", "dynmap", "web", "nodes").normalize()

    // ==============================
    // engine internal
    // ==============================
    // default minecraft world
    private var defaultWorld: World = Bukkit.getWorlds().get(0)

    // reusable Gson instance
    private val gson: Gson = Gson()

    // bukkit plugin binding
    private var plugin: Plugin? = null

    // main ports container
    public var ports: HashMap<String, Port> = hashMapOf()
    
    // saved list of all port names (i.e. keys to ports hashmap)
    public var portNames: List<String> = listOf()
    
    // port groups, PortGroup only contains list of port names not objects themselves
    public var portGroups: List<PortGroup> = listOf()
    
    // map chunk coords -> port, assumes one chunk only has 1 port
    public var chunkToPort: HashMap<ChunkCoord, Port> = hashMapOf()

    // 小地图标记区块 -> 港口，用于按玩家关系着色
    private var mapMarkerPorts: HashMap<Coord, Port> = hashMapOf()
    
    // lookup for chunks that contain a port
    // private var chunksWithPort: HashSet<Coord> = hashSetOf()
    
    // map of player -> task for warping
    public var playerWarpTasks: HashMap<UUID, BukkitTask> = hashMapOf()
    
    // require save
    private var needsSave: Boolean = false

    // periodic save task
    private var saveTask: BukkitTask? = null

    /**
     * Bind to plugin
     */
    public fun initialize(plugin: Plugin) {
        Ports.plugin = plugin
    }

    /**
     * Run when plugin disables
     */
    public fun onDisable() {
        Ports.saveTask?.cancel()
        Ports.savePortData(Ports.pathSave)

        // 清除外部地图标记
        Nodes.setMapMarkers(emptyMap())
        Nodes.mapMarkerOwnerProvider = null
        if ( Bukkit.getPluginManager().getPlugin("squaremap") !== null ) {
            PortSquaremapIntegration.disable()
        }
    }
    
    /**
     * Load engine settings config, update settings
     */
    public fun loadConfig() {
        val plugin = Ports.plugin
        if ( plugin === null ) {
            return
        }

        // get config file
        val configFile = File(plugin.getDataFolder().getPath(), "config.yml")
        if ( !configFile.exists() ) {
            plugin.getLogger().info("未找到配置文件，正在生成默认 config.yml")
            plugin.saveDefaultConfig()
        }

        val config = YamlConfiguration.loadConfiguration(configFile)

        Ports.seaLevel = config.getDouble("seaLevel", Ports.seaLevel)

        Ports.maxDistanceFromPortToWarp = config.getDouble("maxDistanceFromPortToWarp", Ports.maxDistanceFromPortToWarp)
        Ports.maxDistanceFromPortToWarpSquared = Ports.maxDistanceFromPortToWarp * Ports.maxDistanceFromPortToWarp
        
        Ports.baseWarpTime = config.getDouble("baseWarpTime", Ports.BASE_WARP_TIME) * 20.0 // time is in seconds, convert to ticks
        Ports.allowWarpWithoutBoat = config.getBoolean("allowWarpWithoutBoat", Ports.allowWarpWithoutBoat)
        
        Ports.protectDistance = config.getInt("protectDistance", Ports.protectDistance)

        Ports.defaultCostMaterial = Material.matchMaterial(config.getString("defaultCostMaterial") ?: Ports.defaultCostMaterial.toString()) ?: Ports.defaultCostMaterial
        Ports.defaultCostAlly = config.getInt("defaultCostAlly", Ports.defaultCostAlly)
        Ports.defaultCostNeutral = config.getInt("defaultCostNeutral", Ports.defaultCostNeutral)
        Ports.defaultCostEnemy = config.getInt("defaultCostEnemy", Ports.defaultCostEnemy)
        Ports.maxCost = config.getInt("maxCost", Ports.maxCost)

        Ports.beaconPillarMaterial = Material.matchMaterial(config.getString("beaconPillarMaterial") ?: Ports.beaconPillarMaterial.toString()) ?: Ports.beaconPillarMaterial
        Ports.beaconPillarHeight = config.getInt("beaconPillarHeight", Ports.beaconPillarHeight)
        Ports.beaconPillarStartY = config.getInt("beaconPillarStartY", Ports.beaconPillarStartY)
        Ports.beaconLightMaterial = Material.matchMaterial(config.getString("beaconLightMaterial") ?: Ports.beaconLightMaterial.toString()) ?: Ports.beaconPillarMaterial
        Ports.beaconLightHeight = config.getInt("beaconLightHeight", Ports.beaconLightHeight)

        Ports.checkSavePeriod = config.getLong("checkSavePeriod", Ports.checkSavePeriod)

        Ports.dirSave = config.getString("dirSave")?.let{ p -> Paths.get(p) } ?: Ports.dirSave
        Ports.pathSave = config.getString("pathSave")?.let{ p -> Ports.dirSave.resolve(p) } ?: Ports.pathSave
    }

    /**
     * Load ports config
     */
    public fun loadPorts() {
        val plugin = Ports.plugin
        if ( plugin === null ) {
            return
        }

        // get port config file
        val configFile = File(plugin.getDataFolder().getPath(), "ports.yml")
        if ( !configFile.exists() ) {
            plugin.getLogger().info("正在保存默认 ports.yml")
            plugin.saveResource("ports.yml", false)
            return
        }

        val config = YamlConfiguration.loadConfiguration(configFile)

        try {
            // structures to load
            val ports: HashMap<String, Port> = hashMapOf()
            val portNames: ArrayList<String> = ArrayList()
            val portGroups: ArrayList<PortGroup> = ArrayList()
            val chunkToPort: HashMap<ChunkCoord, Port> = hashMapOf()

            // load port groups
            val groupNames: List<String> = config.getList("groups")?.map{ v -> v.toString().lowercase() }?.toList() ?: listOf()
            
            // temp structure to hold ports for each group
            val portGroupsList: ArrayList<ArrayList<String>> = ArrayList(groupNames.size)

            // map port group name -> array index
            val groupNameToIndex: HashMap<String, Int> = hashMapOf()
            for ( (i, name) in groupNames.withIndex() ) {
                groupNameToIndex.put(name, i)
                portGroupsList.add(ArrayList())
            }

            // load ports
            val portsSection = config.getConfigurationSection("ports")
            if ( portsSection !== null ) {
                for ( portNameRaw in portsSection.getKeys(false) ) {
                    val portConfig = portsSection.getConfigurationSection(portNameRaw)
                    if ( portConfig === null ) {
                        continue
                    }

                    // convert raw key to lowercase
                    val portName = portNameRaw.lowercase()

                    if ( !portConfig.isInt("x") || !portConfig.isInt("z") ) {
                        continue
                    }
                    val locX = portConfig.getInt("x")
                    val locZ = portConfig.getInt("z")
                    
                    // convert group names to lowercase
                    val groupNames: List<String> = if ( portConfig.isList("group") ) {
                        portConfig.getStringList("group").map{ s -> s.lowercase() }
                    } else if ( portConfig.isString("group") ) {
                        listOf(portConfig.getString("group")!!.lowercase())
                    } else {
                        listOf()
                    }
                    
                    // map group names to group indices
                    val groups: ArrayList<Int> = ArrayList()
                    for ( name in groupNames ) {
                        val index = groupNameToIndex.get(name)
                        if ( index !== null ) {
                            groups.add(index)
                            portGroupsList.getOrNull(index)?.add(portName)
                        } else {
                            plugin.getLogger().warning("未找到港口分组 '${name}'")
                        }
                    }

                    val isPublic = portConfig.getBoolean("public", true)

                    val warpTimeModifier = portConfig.getDouble("warpTimeModifier", 0.0) * 20.0 // time in seconds, convert to ticks

                    val costMaterial = Material.matchMaterial(portConfig.getString("costMaterial") ?: Ports.defaultCostMaterial.toString()) ?: Ports.defaultCostMaterial
                    val costAlly = portConfig.getInt("costAlly", Ports.defaultCostAlly).coerceIn(0, Ports.maxCost)
                    val costNeutral = portConfig.getInt("costNeutral", Ports.defaultCostNeutral).coerceIn(0, Ports.maxCost)
                    val costEnemy = portConfig.getInt("costEnemy", Ports.defaultCostEnemy).coerceIn(0, Ports.maxCost)

                    // create port
                    val port = Port(
                        portName,
                        locX,
                        locZ,
                        Ports.maxDistanceFromPortToWarp,
                        Ports.protectDistance,
                        Ports.baseWarpTime + warpTimeModifier,
                        groups.toList(),
                        isPublic,
                        costMaterial,
                        costAlly,
                        costNeutral,
                        costEnemy
                    )

                    // for each port, map the chunks its in to it (square AABB around port center)
                    val maxDist = Ports.maxDistanceFromPortToWarp.toInt()
                    val c0 = ChunkCoord.fromBlockCoords(locX, locZ)
                    val c1 = ChunkCoord.fromBlockCoords(locX - maxDist, locZ - maxDist)
                    val c2 = ChunkCoord.fromBlockCoords(locX + maxDist, locZ - maxDist)
                    val c3 = ChunkCoord.fromBlockCoords(locX - maxDist, locZ + maxDist)
                    val c4 = ChunkCoord.fromBlockCoords(locX + maxDist, locZ + maxDist)
                    chunkToPort.put(c0, port)
                    chunkToPort.put(c1, port)
                    chunkToPort.put(c2, port)
                    chunkToPort.put(c3, port)
                    chunkToPort.put(c4, port)
                    
                    ports.put(portName, port)
                    portNames.add(portName)
                }

                // finish port groups
                for ( (i, portList) in portGroupsList.withIndex() ) {
                    portGroups.add(PortGroup(
                        groupNames[i],
                        portList
                    ))
                }
            }

            Ports.ports = ports
            Ports.portNames = portNames.toList()
            Ports.portGroups = portGroups.toList()
            Ports.chunkToPort = chunkToPort

            // save to json
            Ports.saveToJson(Ports.pathDynmap)
        }
        catch ( err: Exception ) {
            err.printStackTrace()
        }
    }

    /**
     * 根据 Ports.ports 重建分组、名称与区块索引
     */
    private fun rebuildIndexes() {
        for ( group in Ports.portGroups ) {
            group.ports.clear()
        }
        for ( (name, port) in Ports.ports ) {
            for ( index in port.groups ) {
                Ports.portGroups.getOrNull(index)?.ports?.add(name)
            }
        }

        Ports.portNames = Ports.ports.keys.toList()

        val chunkToPort: HashMap<ChunkCoord, Port> = hashMapOf()
        val maxDist = Ports.maxDistanceFromPortToWarp.toInt()
        for ( (_, port) in Ports.ports ) {
            chunkToPort.put(ChunkCoord.fromBlockCoords(port.locX, port.locZ), port)
            chunkToPort.put(ChunkCoord.fromBlockCoords(port.locX - maxDist, port.locZ - maxDist), port)
            chunkToPort.put(ChunkCoord.fromBlockCoords(port.locX + maxDist, port.locZ - maxDist), port)
            chunkToPort.put(ChunkCoord.fromBlockCoords(port.locX - maxDist, port.locZ + maxDist), port)
            chunkToPort.put(ChunkCoord.fromBlockCoords(port.locX + maxDist, port.locZ + maxDist), port)
        }
        Ports.chunkToPort = chunkToPort
    }

    /**
     * 注册游戏内创建的港口：写入索引、地图，并持久化
     */
    public fun registerCreatedPort(port: Port) {
        Ports.ports[port.name] = port
        Ports.rebuildIndexes()
        Ports.registerMapMarkers()
        Ports.savePortData(Ports.pathSave)
        Ports.saveToJson(Ports.pathDynmap)

        if ( Bukkit.getPluginManager().getPlugin("squaremap") !== null ) {
            PortSquaremapIntegration.refresh()
        }
    }

    /**
     * 将港口所在区块同步给 bnodes 小地图，并刷新 squaremap 图层
     */
    public fun registerMapMarkers() {
        val markers: HashMap<Coord, String> = hashMapOf()
        val markerPorts: HashMap<Coord, Port> = hashMapOf()
        for ( (name, port) in Ports.ports ) {
            val coord = Coord(port.chunkX, port.chunkZ)
            markers[coord] = name
            markerPorts[coord] = port
        }
        Ports.mapMarkerPorts = markerPorts

        Nodes.setMapMarkers(markers)
        // 归属实时计算，领地易主后小地图颜色会跟着变
        Nodes.mapMarkerOwnerProvider = object: MapMarkerOwnerProvider {
            override fun getOwner(coord: Coord): Town? {
                return Ports.mapMarkerPorts[coord]?.let { Ports.getPortOwner(it) }
            }
        }

        // 立即刷新在线玩家已打开的小地图
        Nodes.renderMinimaps()
    }

    /**
     * Save port json data
     * (For nodes dynmap renderer)
     */
    public fun saveToJson(dir: Path) {
        // create save directory
        if ( !Files.exists(dir) ) {
            return
        }
        var i = 0
        // create json string
        val portsJson = StringBuilder("{\"meta\":{\"type\":\"ports\"},\"ports\":{")
        for ( (name, port) in Ports.ports ) {
            val portGroupNames = port.groups.map{x -> Ports.portGroups.get(x)}.map{x -> "\"${x.name}\""}.joinToString(",")
            portsJson.append("\"${name}\":{")
            portsJson.append("\"groups\":[${portGroupNames}],")
            portsJson.append("\"x\":${port.locX},")
            portsJson.append("\"z\":${port.locZ}")
            portsJson.append("}")
            if ( i < Ports.ports.size - 1 ) {
                portsJson.append(",")
            }
            i += 1
        }
        portsJson.append("}}")

        // save
        saveStringToFile(portsJson.toString(), dir.resolve("ports.json"))
    }

    /**
     * Reload config and background tasks
     */
    public fun reload() {
        // create save path
        Files.createDirectories(Ports.dirSave)

        // stop old shit
        val saveTask = Ports.saveTask
        if ( saveTask !== null ) {
            saveTask.cancel()
            Ports.saveTask = null
        }
        
        // sync save
        if ( Ports.needsSave ) {
            Ports.savePortData(Ports.pathSave)
            Ports.needsSave = false
        }

        // clear data structures
        Ports.ports.clear()
        Ports.portNames = listOf()
        Ports.portGroups = listOf()

        Ports.loadConfig()
        Ports.loadPorts()
        Ports.loadPortData(Ports.pathSave)
        Ports.rebuildIndexes()
        Ports.saveToJson(Ports.pathDynmap)
        Ports.registerMapMarkers()
        Ports.startSaveTask()

        // 刷新 squaremap 港口图层（未安装时跳过）
        if ( Bukkit.getPluginManager().getPlugin("squaremap") !== null ) {
            PortSquaremapIntegration.refresh()
        }

        // print loaded info
        val logger = Ports.plugin!!.getLogger()
        logger.info("已重载")
        logger.info("港口数量：${Ports.portNames.size}")
        logger.info("港口分组数量：${Ports.portGroups.size}")
    }

    /**
     * begin periodic save task
     */
    public fun startSaveTask() {
        Ports.saveTask?.cancel()
        
        Ports.saveTask = Bukkit.getScheduler().runTaskTimer(Ports.plugin!!, object: Runnable {
            override public fun run() {
                Ports.saveTick()
            }
        }, Ports.checkSavePeriod, Ports.checkSavePeriod)
    }

    /**
     * Periodic save tick, schedules an async save if needsSave == true
     */
    public fun saveTick() {
        if ( Ports.needsSave ) {
            Ports.needsSave = false

            Bukkit.getScheduler().runTaskAsynchronously(Ports.plugin!!, object: Runnable {
                override public fun run() {
                    Ports.savePortData(Ports.pathSave)
                }
            })
        }
    }

    /**
     * Saves data for non public ports (owned by towns):
     * - nations denied from using the port
     * - warp costs
     */
    public fun savePortData(path: Path) {
        val portsToSave: ArrayList<PortSaveState> = arrayListOf()

        for ( name in Ports.portNames ) {
            val port = ports.get(name)
            if ( port !== null && (!port.isPublic || port.spawnX !== null) ) {
                val groupNames = if ( port.isCreated ) {
                    port.groups.mapNotNull { Ports.portGroups.getOrNull(it)?.name }
                } else {
                    null
                }

                val saveState = PortSaveState(
                    name,
                    intArrayOf(port.costAlly, port.costNeutral, port.costEnemy),
                    port.deniedNations.map { it.toString() },
                    if ( port.isCreated ) port.locX else null,
                    if ( port.isCreated ) port.locZ else null,
                    groupNames,
                    port.isPublic,
                    port.spawnX,
                    port.spawnY,
                    port.spawnZ,
                    port.closedToAll
                )
                portsToSave.add(saveState)
            }
        }

        val json = gson.toJson(SavedPorts(portsToSave.toList()))
        val buffer = ByteBuffer.wrap(json.toString().toByteArray())
        val fileChannel = AsynchronousFileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        val operation = fileChannel.write(buffer, 0);
        operation.get()
    }

    /**
     * Load user config port data from .json
     */
    public fun loadPortData(path: Path) {
        try {
            if ( !Files.exists(path) ) {
                System.err.println("未找到港口存档：${path}")
                return
            }

            val json = JsonParser().parse(FileReader(path.toString()))

            val gson = Ports.gson
            val savedPortData = gson.fromJson(json, SavedPorts::class.java)

            for ( portData in savedPortData.ports ) {
                try {
                    val portName = portData.name

                    val existing = Ports.ports.get(portName)
                    if ( existing !== null ) {
                        existing.costAlly = portData.costs[0]
                        existing.costNeutral = portData.costs[1]
                        existing.costEnemy = portData.costs[2]
                        existing.spawnX = portData.spawnX
                        existing.spawnY = portData.spawnY
                        existing.spawnZ = portData.spawnZ
                        existing.closedToAll = portData.closedToAll
                        applyDeniedNations(existing, portData.deniedNations)
                        continue
                    }

                    // 只有游戏内创建的港口才带坐标定义
                    val x = portData.x
                    val z = portData.z
                    if ( x === null || z === null ) {
                        continue
                    }

                    val groups: ArrayList<Int> = arrayListOf()
                    portData.groups?.forEach { groupName ->
                        val index = Ports.portGroups.indexOfFirst { it.name.equals(groupName, ignoreCase = true) }
                        if ( index >= 0 ) {
                            groups.add(index)
                        }
                        else {
                            plugin?.logger?.warning("港口 ${portName}：分组 ${groupName} 已不存在")
                        }
                    }

                    val port = Port(
                        portName,
                        x,
                        z,
                        Ports.maxDistanceFromPortToWarp,
                        Ports.protectDistance,
                        Ports.baseWarpTime,
                        groups,
                        portData.isPublic,
                        Ports.defaultCostMaterial,
                        portData.costs.getOrNull(0) ?: Ports.defaultCostAlly,
                        portData.costs.getOrNull(1) ?: Ports.defaultCostNeutral,
                        portData.costs.getOrNull(2) ?: Ports.defaultCostEnemy,
                        hashSetOf(),
                        true
                    )
                    applyDeniedNations(port, portData.deniedNations)
                    port.spawnX = portData.spawnX
                    port.spawnY = portData.spawnY
                    port.spawnZ = portData.spawnZ
                    port.closedToAll = portData.closedToAll

                    Ports.ports[portName] = port
                }
                catch ( err: Exception ) {
                    err.printStackTrace()
                }
            }
        }
        catch ( err: Exception ) {
            err.printStackTrace()
        }
    }

    private fun applyDeniedNations(port: Port, denied: List<String>?) {
        port.deniedNations.clear()
        denied?.forEach { raw ->
            try {
                port.deniedNations.add(UUID.fromString(raw))
            } catch ( err: Exception ) {
                plugin?.logger?.warning("存档中的国家 uuid 无效：${raw}")
            }
        }
    }

    /**
     * 设置港口的固定传送落点
     */
    public fun setPortSpawn(port: Port, x: Int, y: Int, z: Int) {
        port.spawnX = x
        port.spawnY = y
        port.spawnZ = z
        Ports.needsSave = true
    }

    /**
     * 设置港口是否对所有外来者关闭
     */
    public fun setPortClosed(port: Port, closed: Boolean) {
        port.closedToAll = closed
        Ports.needsSave = true
    }

    /**
     * Deny or allow a nation to use the port
     */
    public fun setNationDenied(port: Port, nationUuid: UUID, denied: Boolean): Boolean {
        val changed = if ( denied ) {
            port.deniedNations.add(nationUuid)
        } else {
            port.deniedNations.remove(nationUuid)
        }
        if ( changed ) {
            Ports.needsSave = true
        }
        return changed
    }

    /**
     * Set port warp fee for group
     */
    public fun setPortCost(port: Port, group: String, fee: Int) {
        if ( group == "ally" ) {
            port.costAlly = fee
            Ports.needsSave = true
        }
        else if ( group == "neutral" ) {
            port.costNeutral = fee
            Ports.needsSave = true
        }
        else if ( group == "enemy" ) {
            port.costEnemy = fee
            Ports.needsSave = true
        }
    }

    /**
     * Check if two ports share a group
     */
    public fun shareGroups(port1: Port, port2: Port): Boolean {
        val shared: BooleanArray = BooleanArray(Ports.portGroups.size, {_ -> false})
        for ( i in port1.groups ) {
            shared[i] = true
        }
        for ( i in port2.groups ) {
            if ( shared[i] ) {
                return true
            }
        }
        return false
    }

    /**
     * Get port owner based on who owns chunk
     * If no owner or if port is public, return null
     * If territory occupied, return occupier
     * Else, return territory town (may be null)
     */
    public fun getPortOwner(port: Port): Town? {
        if ( port.isPublic ) {
            return null
        }

        val territory = Nodes.getTerritoryFromChunkCoords(port.chunkX, port.chunkZ)
        if ( territory === null ) {
            return null
        }
        
        val occupier = territory.occupier
        if ( occupier !== null ) {
            return occupier
        }
        
        return territory.town
    }

    /**
     * Create port beacon pillars on port locations
     */
    public fun createBeacons() {
        // get default world for now
        val world = Bukkit.getWorlds().getOrNull(0)
        if ( world === null ) {
            return
        }

        for ( port in Ports.ports.values ) {
            val x = port.locX
            val z = port.locZ
            val yStart = Ports.beaconPillarStartY
            val yEnd = Ports.beaconPillarStartY + Ports.beaconPillarHeight
            val yLightEnd = yEnd + Ports.beaconLightHeight
            
            println("[Ports] creating beacon at ${x} ${z} (from ${yStart} to ${yLightEnd}")
            
            // create pillar
            for ( y in yStart until yEnd ) {
                val block = world.getBlockAt(x, y, z)
                block.setType(Ports.beaconPillarMaterial)
            }

            // create light
            for ( y in yEnd until yLightEnd ) {
                val block = world.getBlockAt(x, y, z)
                block.setType(Ports.beaconLightMaterial)
            }
        }
    }

    /**
     * Removeport beacon pillars on port locations
     */
    public fun removeBeacons() {
        // get default world for now
        val world = Bukkit.getWorlds().getOrNull(0)
        if ( world === null ) {
            return
        }

        for ( port in Ports.ports.values ) {
            val x = port.locX
            val z = port.locZ
            val yStart = Ports.beaconPillarStartY
            val yLightEnd = Ports.beaconPillarStartY + Ports.beaconPillarHeight + Ports.beaconLightHeight

            println("[Ports] removing beacon at ${x} ${z} (from ${yStart} to ${yLightEnd}")

            // remove pillar + light
            for ( y in yStart until yLightEnd ) {
                val block = world.getBlockAt(x, y, z)
                val adjacent = block.getRelative(-1, 0, 0)
                if ( adjacent.type == Material.WATER ) {
                    block.setType(Material.WATER)
                }
                else {
                    block.setType(Material.AIR)
                }
            }
        }
    }

    /**
     * Player try to warp to a port
     */
    public fun doWarp(
        player: Player,
        destinationName: String,
        confirmed: Boolean
    ) {
        val playerUuid = player.getUniqueId()

        // check if player is already warping
        if ( playerWarpTasks.contains(playerUuid) ) {
            Message.print(player, "${ChatColor.RED}你已经在传送中")
            return
        }

        // get port player is at
        val locPlayer = player.location
        val chunkCoord = ChunkCoord.fromBlockCoords(locPlayer.getBlockX(), locPlayer.getBlockZ())
        val source = Ports.chunkToPort.get(chunkCoord)
        if ( source === null ) {
            Message.print(player, "${ChatColor.RED}你必须站在港口附近才能传送到其他港口")
            return
        }
        else {
            val px = player.location.x
            val pz = player.location.z
            if ( px < source.warpXMin || px > source.warpXMax || pz < source.warpZMin || pz > source.warpZMax ) {
                Message.error(player, "你必须位于港口 ${maxDistanceFromPortToWarp} 格范围内才能传送")
                return
            }
        }

        // check if port exists
        val destination = Ports.ports.get(destinationName.lowercase())
        if ( destination === null ) {
            Message.error(player, "港口不存在……")
            return
        }

        // check if port is same
        if ( source === destination ) {
            Message.error(player, "你已经在当前港口了……")
            return
        }

        // verify ports share groups
        if ( !Ports.shareGroups(source, destination) ) {
            Message.error(player, "这两个港口不在同一个区域分组中……")
            return
        }

        // acquire costs and access based on port
        var cost = 0
        var costMaterial = Material.AIR

        // owned port, check permissions
        if ( !destination.isPublic ) {
            val owner = Ports.getPortOwner(destination)
            if ( owner === null ) {
                // allow warp as if public for now
            }
            else {
                val relation = Nodes.getRelationshipOfPlayerToTown(player, owner)
                val playerNation = Nodes.getTownFromPlayer(player)?.nation
                val deniedByNation = playerNation !== null && destination.deniedNations.contains(playerNation.uuid)
                val closedToAll = destination.closedToAll && relation != DiplomaticRelationship.TOWN && relation != DiplomaticRelationship.NATION

                // 规则：本镇/同国/盟友/中立默认开放，敌对强制关闭；
                // 城主可把个别国家加入黑名单，或关闭港口禁止所有外来者
                val access: Boolean
                when ( relation ) {
                    DiplomaticRelationship.TOWN,
                    DiplomaticRelationship.NATION -> {
                        access = true
                        cost = 0
                    }

                    DiplomaticRelationship.ALLY -> {
                        access = !closedToAll && !deniedByNation
                        cost = destination.costAlly
                    }

                    DiplomaticRelationship.NEUTRAL -> {
                        access = !closedToAll && !deniedByNation
                        cost = destination.costNeutral
                    }

                    DiplomaticRelationship.ENEMY -> {
                        access = false
                        cost = destination.costEnemy
                    }
                }
                
                costMaterial = destination.costMaterial

                if ( access == false ) {
                    if ( relation == DiplomaticRelationship.ENEMY ) {
                        Message.error(player, "港口 ${destinationName} 禁止敌对势力使用（归属：${owner.name}）")
                    }
                    else if ( closedToAll ) {
                        Message.error(player, "港口 ${destinationName} 已对所有外来者关闭（归属：${owner.name}）")
                    }
                    else {
                        Message.error(player, "港口 ${destinationName} 的所有者 ${owner.name} 已对你所在的国家关闭")
                    }
                    return
                }
                
                // require confirmation if port has a fee
                if ( cost > 0 && destination.costMaterial != Material.AIR && confirmed == false ) {
                    if ( confirmed == false ) {
                        Message.print(player, "${ChatColor.AQUA}港口 ${destinationName} 的所有者 ${owner.name} 设置了传送费用：${cost} ${destination.costMaterial}，输入 \"/port warp ${destinationName} confirm\" 确认传送")
                        return
                    }
                    else if ( !player.getInventory().contains(destination.costMaterial, cost) ) {
                        Message.error(player, "你的物品不足以支付港口 ${destinationName}（所有者 ${owner.name}）的传送费用：${cost} ${destination.costMaterial}")
                        return
                    }
                }

            }
        }

        // determine who is warping and time:
        val playersToWarp: ArrayList<Player> = arrayListOf()
        val entitiesToWarp: ArrayList<Entity> = arrayListOf()
        var warpTime = destination.warpTime

        // 1. player by itself, no vehicle
        val entityVehicle = player.getVehicle()
        if ( entityVehicle === null ) {
            if ( !Ports.allowWarpWithoutBoat ) {
                Message.error(player, "你必须乘坐船才能传送到港口")
                return
            }

            playersToWarp.add(player)
        }
        else {
            // 2. player in a boat
            if ( entityVehicle is Boat ) {
                entitiesToWarp.add(entityVehicle)
            }
            // // 3. player in a custom plugin vehicle (ArmorStand only)
            // else if ( entityVehicle.type == EntityType.ARMOR_STAND ) {
            //     // TODO
            // }
        }

        // do warp
        val task = PortWarpTask(
            player,
            destination,
            playersToWarp.toList(),
            entitiesToWarp.toList(),
            player.location.clone(),
            costMaterial,
            cost,
            warpTime,
            2.0
        )
        
        // run asynchronous warp timer
        Ports.playerWarpTasks.put(
            player.getUniqueId(),
            task.runTaskTimerAsynchronously(Ports.plugin!!, 2, 2)
        )
    }

    /**
     * Task for running warp
     */
    public class PortWarpTask(
        val player: Player,
        val destination: Port,
        val playersToWarp: List<Player>,
        val entitiesToWarp: List<Entity>,
        val initialLoc: Location,
        val costMaterial: Material,
        val costAmount: Int,
        val timeWarp: Double,
        val tick: Double
    ): BukkitRunnable() {
        private val locX = initialLoc.getBlockX()
        private val locY = initialLoc.getBlockY()
        private val locZ = initialLoc.getBlockZ()
    
        // remaining time counter
        private var time = timeWarp
    
        override fun run() {
            // check if player moved
            val location = player.location
            if ( locX != location.getBlockX() || locY != location.getBlockY() || locZ != location.getBlockZ() ) {
                Message.announcement(player, "${ChatColor.RED}你移动了，传送已取消……")
                this.cancel()

                // schedule main thread to remove cancelled task
                Bukkit.getScheduler().runTask(Ports.plugin!!, object: Runnable {
                    override public fun run() {
                        Ports.playerWarpTasks.remove(player.getUniqueId())
                    }
                })

                return
            }
            
            time -= tick
            
            if ( time <= 0.0 ) {
                this.cancel()

                // schedule main thread to finish warp
                Bukkit.getScheduler().runTask(Ports.plugin!!, object: Runnable {
                    override public fun run() {
                        Ports.playerWarpTasks.remove(player.getUniqueId())
                
                        // 免费传送（本镇/同国/无主港口）不扣费，避免 ItemStack 数量为 0
                        if ( costAmount > 0 && costMaterial != Material.AIR ) {
                            val playerInventory = player.getInventory()
                            if ( playerInventory.contains(costMaterial, costAmount) ) {
                                playerInventory.removeItem(ItemStack(costMaterial, costAmount))
                            } else {
                                Message.announcement(player, "${ChatColor.RED}你的物品不足以支付传送费用（${costAmount} ${costMaterial}）……")
                                return
                            }
                        }

                        // do warp
                        Ports.warp(
                            destination,
                            playersToWarp,
                            entitiesToWarp,
                        )

                        Message.announcement(player, "${ChatColor.GREEN}已传送到 ${destination.name}")
                    }
                })
            }
            else {
                val progress = 1.0 - (time / timeWarp)
                Message.announcement(player, "传送中 ${ChatColor.GREEN}${progressBar(progress)}")
            }
        }
    }

    /**
     * Actually runs warp on player/vehicle
     */
    public fun warp(
        destination: Port,
        playersToWarp: List<Player>,
        entitiesToWarp: List<Entity>,
        // vehiclesToWarp: List<Vehicle> // TODO: custom vehicles
    ) {
        // calculate destination location
        val portX = destination.locX
        val portZ = destination.locZ

        // 固定传送落点（若已用 setspawn 设置）
        val spawnX = destination.spawnX
        val spawnY = destination.spawnY
        val spawnZ = destination.spawnZ

        // calculate random offset from port center pillar
        val rand = ThreadLocalRandom.current()
        val xoffset0 = rand.nextDouble() * Ports.maxDistanceFromPortToWarp
        val zoffset0 = rand.nextDouble() * Ports.maxDistanceFromPortToWarp

        // require |x|, |z| > 1.5 so don't get stuck in pillar
        val xoff = if ( xoffset0 > 0.0 && xoffset0 < 1.5 ) {
            1.5
        } else if ( xoffset0 < 0.0 && xoffset0 > -1.5 ) {
            -1.5
        } else {
            xoffset0
        }

        val zoff = if ( zoffset0 > 0.0 && zoffset0 < 1.5 ) {
            1.5
        } else if ( zoffset0 < 0.0 && zoffset0 > -1.5 ) {
            -1.5
        } else {
            zoffset0
        }

        val x = spawnX?.plus(0.5) ?: (portX + xoff)
        val z = spawnZ?.plus(0.5) ?: (portZ + zoff)
        val fixedY = spawnY?.toDouble()

        for ( player in playersToWarp ) {
            val loc = Location(
                Ports.defaultWorld,
                x,
                fixedY ?: Ports.seaLevel,
                z
            )

            player.teleport(loc)
        }

        for ( entity in entitiesToWarp ) {
            val loc = Location(
                Ports.defaultWorld,
                x,
                fixedY ?: entity.location.y,
                z
            )

            Ports.teleportEntity(entity, loc)
        }

        // for ( vehicle in vehiclesToWarp ) {
        //     val loc = Location(
        //         Ports.defaultWorld,
        //         x,
        //         vehicle.location.y,
        //         z
        //     )

        //     val chunk = loc.getChunk()
        //     chunk.load()

        //     vehicle.teleport(loc)
        // }
    }

    /**
     * Handle warping entity which may have passenger
     */
    public fun teleportEntity(entity: Entity, destination: Location) {
        val passengers = entity.getPassengers()
        for ( p in passengers ) {
            entity.removePassenger(p)
            p.teleport(destination)
        }

        // schedule entity teleport
        Bukkit.getScheduler().runTaskLater(Ports.plugin!!, object: Runnable {
            override public fun run() {
                entity.teleport(destination)
            }
        }, 1L)

        // schedule re-attaching player to boat
        Bukkit.getScheduler().runTaskLater(Ports.plugin!!, object: Runnable {
            override public fun run() {
                for ( p in passengers ) {
                    entity.addPassenger(p)
                }
            }
        }, 2L)
    }
}
