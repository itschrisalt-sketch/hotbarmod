package com.chrisser.hotbarmod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Client-side mod: use saved hotbars in Survival.
 * Hold "Save Toolbar Activator" (default C) + tap 1-9 to save.
 * Hold "Load Toolbar Activator" (default X) + tap 1-9 to load.
 * Loading only rearranges items you already carry. It never spawns anything.
 */
public class HotbarMod implements ClientModInitializer {
	public static final Logger LOGGER = LoggerFactory.getLogger("hotbarmod");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int SIZE = 9;

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("hotbarmod-hotbars.json");
	}

	@Override
	public void onInitializeClient() {
		// START of tick: our check runs before vanilla would use the number key to change the selected slot.
		ClientTickEvents.START_CLIENT_TICK.register(HotbarMod::tick);
		LOGGER.info("HotbarMod loaded: hold C + 1-9 to save, X + 1-9 to load (Survival).");
	}

	private static void tick(Minecraft mc) {
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null || mc.screen != null) return;
		// Creative already has this built in. Spectators have no hotbar.
		if (player.isCreative() || player.isSpectator()) return;

		boolean save = mc.options.keySaveHotbarActivator.isDown();
		boolean load = mc.options.keyLoadHotbarActivator.isDown();
		if (!save && !load) return;

		KeyMapping[] keys = mc.options.keyHotbarSlots;
		for (int i = 0; i < keys.length && i < SIZE; i++) {
			boolean pressed = false;
			while (keys[i].consumeClick()) pressed = true; // consume so vanilla doesn't switch slots
			if (!pressed) continue;
			if (save) saveHotbar(mc, player, i);
			else loadHotbar(mc, player, i);
			return;
		}
	}

	// ---------- Saving ----------

	private static void saveHotbar(Minecraft mc, LocalPlayer player, int slot) {
		RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, mc.level.registryAccess());
		Inventory inv = player.getInventory();
		JsonArray arr = new JsonArray();
		for (int i = 0; i < SIZE; i++) {
			ItemStack stack = inv.getItem(i);
			JsonElement encoded = ItemStack.OPTIONAL_CODEC.encodeStart(ops, stack).result().orElseGet(JsonObject::new);
			arr.add(encoded);
		}
		JsonObject root = readRoot();
		root.add(String.valueOf(slot + 1), arr);
		try {
			Path f = file();
			Files.createDirectories(f.getParent());
			Files.writeString(f, GSON.toJson(root), StandardCharsets.UTF_8);
			syncToVanilla(mc, player, slot);
			status(player, "Hotbar " + (slot + 1) + " saved");
		} catch (IOException e) {
			LOGGER.error("Could not save hotbars", e);
			status(player, "Could not save hotbar (see log)");
		}
	}

	/** Also writes the slot into vanilla's own saved hotbars (hotbar.nbt) so Creative mode shows it too. */
	private static void syncToVanilla(Minecraft mc, LocalPlayer player, int slot) {
		try {
			var manager = mc.getHotbarManager();
			var vanillaHotbar = manager.get(slot);
			vanillaHotbar.storeFrom(player.getInventory(), mc.level.registryAccess());
			manager.save();
		} catch (Exception e) {
			LOGGER.error("Could not sync to vanilla hotbar.nbt", e);
		}
	}

	private static JsonObject readRoot() {
		try {
			Path f = file();
			if (Files.exists(f)) {
				JsonElement e = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8));
				if (e.isJsonObject()) return e.getAsJsonObject();
			}
		} catch (Exception e) {
			LOGGER.error("Could not read hotbars file", e);
		}
		return new JsonObject();
	}

	// ---------- Loading ----------

	private static void loadHotbar(Minecraft mc, LocalPlayer player, int slot) {
		JsonObject root = readRoot();
		JsonElement el = root.get(String.valueOf(slot + 1));
		if (el == null || !el.isJsonArray()) {
			status(player, "Hotbar " + (slot + 1) + " is empty");
			return;
		}
		RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, mc.level.registryAccess());
		JsonArray arr = el.getAsJsonArray();
		ItemStack[] target = new ItemStack[SIZE];
		for (int i = 0; i < SIZE; i++) {
			target[i] = ItemStack.EMPTY;
			if (i < arr.size()) {
				target[i] = ItemStack.OPTIONAL_CODEC.parse(ops, arr.get(i)).result().orElse(ItemStack.EMPTY);
			}
		}

		Inventory inv = player.getInventory();
		boolean[] done = new boolean[SIZE];
		int missing = 0;

		// Slots that are empty in the save, or already correct, stay untouched.
		for (int i = 0; i < SIZE; i++) {
			if (target[i].isEmpty() || matches(inv.getItem(i), target[i], true)) done[i] = true;
		}

		for (int i = 0; i < SIZE; i++) {
			if (done[i]) continue;
			int src = find(inv, target[i], done, i, true);
			if (src < 0) src = find(inv, target[i], done, i, false); // ignore durability / repair cost
			if (src < 0) {
				missing++;
				continue;
			}
			// Container slots: main inventory 9-35 are the same ids, hotbar is 36-44.
			int menuSlot = src < SIZE ? 36 + src : src;
			mc.gameMode.handleInventoryMouseClick(player.inventoryMenu.containerId, menuSlot, i, ClickType.SWAP, player);
			done[i] = true;
		}

		if (missing > 0) status(player, "Hotbar " + (slot + 1) + " loaded - " + missing + " missing item(s)");
		else status(player, "Hotbar " + (slot + 1) + " loaded");
	}

	/** Finds an inventory index (0-35) holding a match for the wanted stack. Main inventory first, then unfinished hotbar slots. */
	private static int find(Inventory inv, ItemStack wanted, boolean[] done, int self, boolean exact) {
		for (int j = SIZE; j < 36; j++) {
			if (matches(inv.getItem(j), wanted, exact)) return j;
		}
		for (int j = 0; j < SIZE; j++) {
			if (j == self || done[j]) continue;
			if (matches(inv.getItem(j), wanted, exact)) return j;
		}
		return -1;
	}

	private static boolean matches(ItemStack have, ItemStack want, boolean exact) {
		if (have.isEmpty() || want.isEmpty()) return false;
		if (exact) return ItemStack.isSameItemSameComponents(have, want);
		if (!have.is(want.getItem())) return false;
		ItemStack a = have.copy();
		ItemStack b = want.copy();
		a.remove(DataComponents.DAMAGE);
		b.remove(DataComponents.DAMAGE);
		a.remove(DataComponents.REPAIR_COST);
		b.remove(DataComponents.REPAIR_COST);
		return ItemStack.isSameItemSameComponents(a, b);
	}

	private static void status(LocalPlayer player, String text) {
		player.displayClientMessage(Component.literal(text), true);
	}
}
