/**
 * Ports system
 * 
 * Note: theres multithreaded read to save ports state with
 * non concurrent/synchronized HashMap. Other thread only reads
 * to save state, no structural change to HashMap, so mostly ok
 * but may potentially cause mismatched save
 */

package phonon.ports

import org.bukkit.plugin.java.JavaPlugin

/*
 * Implement bukkit plugin interface
 */
public class PortPlugin : JavaPlugin() {

    override fun onEnable() {
        // measure load time
        val timeStart = System.currentTimeMillis()

        val logger = this.getLogger()
        val pluginManager = this.getServer().getPluginManager()

        // load everything
        Ports.initialize(this)
        Ports.reload()

        // register listener
        pluginManager.registerEvents(PortsProtectionListener(), this)
        pluginManager.registerEvents(PortGui(this), this)

        // register commands
        this.getCommand("port")?.setExecutor(PortCommand)
        this.getCommand("port")?.setTabCompleter(PortCommand)
        this.getCommand("portadmin")?.setExecutor(PortAdminCommand)
        this.getCommand("portadmin")?.setTabCompleter(PortAdminCommand)

        // print load time
        val timeEnd = System.currentTimeMillis()
        val timeLoad = timeEnd - timeStart
        logger.info("bports 已启用，耗时 ${timeLoad}ms")

        // print success message
        logger.info("港口系统加载完成")
    }

    override fun onDisable() {
        Ports.onDisable()
        logger.info("bports 已卸载")
    }
}
