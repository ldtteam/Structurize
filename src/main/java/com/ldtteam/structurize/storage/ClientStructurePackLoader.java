package com.ldtteam.structurize.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ldtteam.structurize.Network;
import com.ldtteam.structurize.Structurize;
import com.ldtteam.structurize.api.util.Log;
import com.ldtteam.structurize.api.util.Utils;
import com.ldtteam.structurize.api.util.constant.Constants;
import com.ldtteam.structurize.network.messages.NotifyServerAboutStructurePacksMessage;
import com.ldtteam.structurize.network.messages.SyncSettingsToServer;
import com.ldtteam.structurize.storage.rendering.RenderingCache;
import com.ldtteam.structurize.util.JavaUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.forgespi.language.IModInfo;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.ldtteam.structurize.api.util.constant.Constants.*;

/**
 * Client side structure pack discovery.
 */
public class ClientStructurePackLoader
{
    /**
     * Different states of the client structure loading progress.
     */
    public enum ClientLoadingState
    {
        LOADING,
        FINISHED_LOADING,
        SYNCING,
        FINISHED_SYNCING
    }

    /**
     * Set after the client finished loading the schematics.
     */
    public static volatile ClientLoadingState loadingState = ClientLoadingState.LOADING;

    /**
     * Special executor for pack sync to not deadlock with query executor.
     */
    private static final ExecutorService SYNC_EXECUTOR = Executors.newSingleThreadExecutor(runnable ->
    {
        final Thread thread = new Thread(runnable, "Structurize Pack Sync");
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((t, e) -> Log.getLogger().error("Structurize pack sync thread errored!", e));
        return thread;
    });

    /**
     * Called on client mod construction.
     */
    public static void onClientLoading()
    {
        final List<Path> modPaths = new ArrayList<>();
        final List<String> modList = new ArrayList<>();
        for (IModInfo mod : ModList.get().getMods())
        {
            modPaths.add(mod.getOwningFile().getFile().findResource(BLUEPRINT_FOLDER, mod.getModId()));
            modList.add(mod.getModId());
        }

        if (Minecraft.getInstance() == null)
        {
            // RunData
            return;
        }

        final Path gameFolder = Minecraft.getInstance().gameDirectory.toPath();

        SYNC_EXECUTOR.execute(() ->
        {
            // This loads from the jar
            for (final Path modPath : modPaths)
            {
                try
                {
                    try (final Stream<Path> paths = Files.list(modPath))
                    {
                        paths.forEach(element -> StructurePacks.discoverPackAtPath(element, true, modList, false, modPath.toString().split("/")[1]));
                    }
                }
                catch (IOException e)
                {
                    Log.getLogger().warn("Failed loading packs from mod path: " + modPath.toString());
                }
            }

            // Now we load from the main folder.
            try
            {
                final Path outputPath = gameFolder.resolve(BLUEPRINT_FOLDER);
                if (!Files.exists(outputPath))
                {
                    Files.createDirectory(outputPath);
                }

                final Path clientPackPath = outputPath.resolve(Utils.getSafePackName(Minecraft.getInstance().getUser().getName()).toLowerCase(Locale.US));
                if (!Files.exists(clientPackPath))
                {
                    Files.createDirectory(clientPackPath);
                    Files.createDirectory(clientPackPath.resolve(SCANS_FOLDER));
                    JsonObject jsonObject = new JsonObject();
                    jsonObject.addProperty("version", 1);
                    jsonObject.addProperty("pack-format", 1);
                    jsonObject.addProperty("desc", "This is your local Structurepack. This is where all your scans go.");
                    final JsonArray authorArray = new JsonArray();
                    authorArray.add(Minecraft.getInstance().getUser().getName());
                    jsonObject.add("authors", authorArray);
                    final JsonArray modsArray = new JsonArray();
                    modsArray.add(Constants.MOD_ID);
                    jsonObject.add("mods", modsArray);
                    jsonObject.addProperty("name", Minecraft.getInstance().getUser().getName());
                    jsonObject.addProperty("icon",  "");

                    Files.write(clientPackPath.resolve("pack.json"), jsonObject.toString().getBytes());
                }

                try (final Stream<Path> paths = Files.list(outputPath))
                {
                    paths.forEach(element -> StructurePacks.discoverPackAtPath(element, false, modList, false, LOCAL));
                }
            }
            catch (IOException e)
            {
                Log.getLogger().warn("Failed loading packs from main folder path: " + gameFolder.toString());
            }

            Log.getLogger().warn("Finished discovering Client Structure packs");

            loadingState = ClientLoadingState.FINISHED_LOADING;
        });
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onWorldTick(final TickEvent.ClientTickEvent event)
    {
        if (event.phase == TickEvent.Phase.START)
        {
            if (Minecraft.getInstance().level != null && loadingState == ClientLoadingState.FINISHED_LOADING)
            {
                if (Minecraft.getInstance().isSingleplayer())
                {
                    loadingState = ClientLoadingState.FINISHED_SYNCING;
                    StructurePacks.setFinishedLoading();
                    StructurePacks.ensureSelectedPack();
                    return;
                }

                loadingState = ClientLoadingState.SYNCING;
                Network.getNetwork().sendToServer(new NotifyServerAboutStructurePacksMessage(StructurePacks.getPackMetas()));
            }
            else if (Minecraft.getInstance().level == null && (loadingState == ClientLoadingState.SYNCING || loadingState == ClientLoadingState.FINISHED_SYNCING))
            {
                Log.getLogger().warn("Client logged off. Resetting Pack Meta and Reloading State");
                loadingState = ClientLoadingState.LOADING;
                StructurePacks.resetFinishedLoading();
                StructurePacks.clearPacks();
                RenderingCache.clear();
                onClientLoading();
            }
        }
    }

    /**
     * Mark the client sync as concluded and release everything waiting on the loading barrier.
     */
    private static void finishSync()
    {
        loadingState = ClientLoadingState.FINISHED_SYNCING;
        StructurePacks.setFinishedLoading();
        StructurePacks.ensureSelectedPack();
    }

    /**
     * On receiving server structure pack update.
     *
     * @param serverStructurePacks the server structure packs.
     */
    public static void onServerSyncAttempt(final Map<String, Double> serverStructurePacks)
    {
        Network.getNetwork().sendToServer(new SyncSettingsToServer());

        if (serverStructurePacks.isEmpty())
        {
            // Most likely single player. Skip.
            finishSync();
            return;
        }
        
        if (serverStructurePacks.containsKey(Minecraft.getInstance().player.getGameProfile().getName()))
        {
            Minecraft.getInstance().player.sendSystemMessage(Component.translatable("structurize.pack.equaluser.error"));
        }

        boolean needsChanges = checkPackDifferences(serverStructurePacks);
        for (final String packKey : serverStructurePacks.keySet())
        {
            if (!StructurePacks.hasPack(packKey))
            {
                needsChanges = true;
                break;
            }
        }

        if (!needsChanges)
        {
            // No new packs have be synced and no updated packs have to be synced.
            finishSync();
        }
    }

    /**
     * Verify all the incoming server packs against the local ones
     *
     * @param serverStructurePacks the server structure packs.
     */
    private static boolean checkPackDifferences(final Map<String, Double> serverStructurePacks)
    {
        boolean needsChanges = false;
        for (final StructurePackMeta pack : StructurePacks.getPackMetas())
        {
            // Assume the pack is fine by default
            pack.setDisabled(false);

            // Validate the version of the server pack
            final double version = serverStructurePacks.getOrDefault(pack.getName(), -1.0);

            // If the server pack version is -1 it means the server doesn't have this pack
            if (version == -1)
            {
                if (!Structurize.getConfig().getServer().allowPlayerSchematics.get())
                {
                    pack.setDisabled(true);
                }
            }
            // Version on the client is different
            else if (version != pack.getVersion())
            {
                // If the pack is immutable, meaning from a jar, we cannot update it, so it becomes disabled
                if (pack.isImmutable())
                {
                    pack.setDisabled(true);
                }
                // If the pack is mutable, we remove the local copy and tell the server we want to synchronize this pack anew
                // On the next iteration, the client should tell the server it's now missing this pack, which should initiate a copy from the server
                else
                {
                    StructurePacks.removePack(pack.getName());
                    needsChanges = true;
                }
            }
        }
        return needsChanges;
    }

    /**
     * On reception of a new structure pack.
     *
     * @param name the name of the structure pack.
     * @param payload the payload of the pack.
     * @param eol if last sync.
     */
    public static void onStructurePackTransfer(final String name, final ByteBuf payload, final boolean eol)
    {
        final String packName = Utils.getSafePackName(name);
        if (packName.isEmpty())
        {
            if (!name.isEmpty())
            {
                Log.getLogger().warn("Server sent suspicious pack name: (ignoring). " + name);
            }
            payload.release();
            if (eol)
            {
                finishSync();
            }
            return;
        }
        Log.getLogger().warn("Received Structure pack from the Server: " + packName);

        SYNC_EXECUTOR.execute(() ->
        {
            try
            {
                unpackTransferredPack(packName, payload);
            }
            catch (final Exception ex)
            {
                Log.getLogger().error("Failed to apply structure pack from the server: " + packName, ex);
            }
            finally
            {
                payload.release();
                if (eol)
                {
                    finishSync();
                }
            }
        });
    }

    /**
     * Replace the local copy of a pack with the zipped payload received from the server and register it.
     *
     * @param packName the sanitized pack name.
     * @param payload the zipped pack.
     */
    private static void unpackTransferredPack(final String packName, final ByteBuf payload)
    {
        final StructurePackMeta pack = StructurePacks.removePack(packName);
        if (pack != null && !pack.isImmutable() && !JavaUtils.deleteDirectory(pack.getPath()))
        {
            Log.getLogger().warn("Error trying to delete pack: " + packName);
        }

        final Path structureFolder = Minecraft.getInstance().gameDirectory.toPath().resolve(BLUEPRINT_FOLDER).normalize();
        final Path childPath = structureFolder.resolve(packName);
        if (Files.isSymbolicLink(childPath))
        {
            Log.getLogger().warn("Refusing to overwrite symlinked pack folder: " + childPath);
            return;
        }

        JavaUtils.deleteDirectory(childPath);

        try (ZipInputStream zis = new ZipInputStream(new ByteBufInputStream(payload)))
        {
            ZipEntry zipEntry = zis.getNextEntry();

            final Path rootPath = Files.createDirectory(childPath);
            while (zipEntry != null)
            {
                boolean isDirectory = zipEntry.isDirectory();
                final Path newPath;
                try
                {
                    newPath = zipSlipProtect(zipEntry, rootPath);
                }
                catch (final InvalidPathException ex)
                {
                    Log.getLogger().warn("Skipping file with a name that is invalid on this system in pack {}: {}", packName, zipEntry.getName());
                    zipEntry = zis.getNextEntry();
                    continue;
                }

                try
                {
                    if (isDirectory)
                    {
                        Files.createDirectories(newPath);
                    }
                    else
                    {
                        if (newPath.getParent() != null)
                        {
                            if (Files.notExists(newPath.getParent()))
                            {
                                Files.createDirectories(newPath.getParent());
                            }
                        }

                        Files.copy(zis, newPath, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                catch (final IOException ex)
                {
                    // e.g. Windows reserved names (CON, NUL, ...) or over-long paths: lose one scan, not the whole pack.
                    Log.getLogger().warn("Failed to extract {} from pack {}", zipEntry.getName(), packName, ex);
                }

                zipEntry = zis.getNextEntry();
            }
            zis.closeEntry();

            final List<String> modList = new ArrayList<>();
            for (IModInfo mod : ModList.get().getMods())
            {
                modList.add(mod.getModId());
            }

            // now load what we unzipped.
            StructurePacks.discoverPackAtPath(rootPath, true, modList, false, LOCAL);
        }
        catch (final IOException ex)
        {
            Log.getLogger().error("Unable to read datapack from zip", ex);
        }
    }

    public static Path zipSlipProtect(ZipEntry zipEntry, Path targetDir) throws IOException
    {
        Path targetDirResolved = targetDir.resolve(zipEntry.getName());
        Path normalizePath = targetDirResolved.normalize();
        if (!normalizePath.startsWith(targetDir.normalize()))
        {
            throw new IOException("Bad zip entry: " + zipEntry.getName());
        }

        return normalizePath;
    }

    /**
     * Handles the save message of scans.
     *
     * @param compound compound to store.
     * @param fileName milli seconds for fileName.
     */
    public static void handleSaveScanMessage(final CompoundTag compound, final String fileName)
    {
        final String packName = Utils.getSafePackName(Minecraft.getInstance().getUser().getName());

        final Path scansFolder = Minecraft.getInstance().gameDirectory.toPath()
                .resolve(BLUEPRINT_FOLDER)
                .resolve(packName.toLowerCase(Locale.US))
                .resolve(SCANS_FOLDER)
                .toAbsolutePath()
                .normalize();

        final Path targetPath;
        try
        {
            targetPath = scansFolder.resolve(fileName).normalize();
        }
        catch (final InvalidPathException e)
        {
            return;
        }

        if (!targetPath.startsWith(scansFolder) || targetPath.equals(scansFolder))
        {
            Log.getLogger().warn("Rejected scan save request with unsafe file name: {}", fileName);
            return;
        }

        StructurePacks.switchSelectedPack(StructurePacks.getStructurePack(Utils.getSafePackName(Minecraft.getInstance().getUser().getName())));
        RenderingCache.getOrCreateBlueprintPreviewData("blueprint").setBlueprintFuture(
        StructurePacks.storeBlueprint(packName, compound, targetPath));
        RenderingCache.getOrCreateBlueprintPreviewData("blueprint").setPos(null);
        Minecraft.getInstance().player.displayClientMessage(Component.translatable("Scan successfully saved as %s", fileName), false);
    }
}
