package net.robinfriedli.aiode.cron.tasks;

import org.slf4j.LoggerFactory;

import net.dv8tion.jda.api.sharding.ShardManager;
import net.robinfriedli.aiode.Aiode;
import net.robinfriedli.aiode.concurrent.CommandExecutionQueueManager;
import net.robinfriedli.aiode.cron.AbstractCronTask;
import net.robinfriedli.aiode.discord.GuildContext;
import net.robinfriedli.aiode.discord.GuildManager;
import net.robinfriedli.aiode.discord.listeners.GuildManagementListener;
import net.robinfriedli.exec.Mode;
import org.quartz.JobExecutionContext;

/**
 * Task that periodically removes {@link GuildContext} instances belonging to guilds that are no longer associated with
 * this bot and whose exit was not picked up by the {@link GuildManagementListener}
 */
public class ClearAbandonedGuildContextsTask extends AbstractCronTask {

    @Override
    protected void run(JobExecutionContext jobExecutionContext) {
        Aiode aiode = Aiode.get();
        ShardManager shardManager = aiode.getShardManager();
        GuildManager guildManager = aiode.getGuildManager();
        CommandExecutionQueueManager executionQueueManager = aiode.getExecutionQueueManager();

        int removedGuilds = 0;
        for (GuildContext guildContext : guildManager.getGuildContexts()) {
            long guildId = guildContext.getGuildId();
            if (guildContext.isGuildMissing()
                && shardManager.getGuildById(guildId) == null
                && guildManager.removeGuildContext(guildContext)) {
                executionQueueManager.removeGuild(guildId);
                ++removedGuilds;
            }
        }

        if (removedGuilds > 0) {
            LoggerFactory.getLogger(getClass()).info("Removed {} abandoned guild contexts", removedGuilds);
        }
    }

    @Override
    protected Mode getMode() {
        return Mode.create();
    }
}
