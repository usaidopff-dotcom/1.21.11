package com.bonebot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.tooltip.TooltipType;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BoneBot (Minecraft 1.21.11): ON/OFF key (default R).
 * Loop: /shop -> Mob Drops -> Bone -> Chest -> "Buy 36 stacks" -> /orders bone -> best order >= MIN_PRICE
 *       -> Deliver Items (shift-click bones) -> close -> Confirm Delivery -> click Confirm -> repeat.
 */
public class BoneBot implements ClientModInitializer {
	// ---- settings ----
	static final double MIN_PRICE = 150;     // only orders paying >= this per bone
	static final int ACTION_DELAY = 4;       // ticks between actions (20 ticks = 1 sec)
	static final int RETRY_DELAY = 100;      // wait when no matching order is found
	// ------------------

	// matches "Item: 500Kx Bone" but NOT "Bone Block" / "Bone Meal"
	static final Pattern ITEM_BONE = Pattern.compile("Item:[^\\n]*\\bBone\\b(?!\\s*(?:Block|Meal))", Pattern.CASE_INSENSITIVE);
	static final Pattern PRICE = Pattern.compile("\\$\\s*([\\d.,]+)\\s*([kKmMbB]?)\\s*each");

	private KeyBinding toggleKey;
	private boolean enabled = false;
	private int delay = 0;
	private int noScreenTicks = 0;
	private boolean stuckWithBones = false;
	private int pageHops = 0;

	@Override
	public void onInitializeClient() {
		KeyBinding.Category category = KeyBinding.Category.create(Identifier.of("bonebot", "main"));
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
			"key.bonebot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, category));
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
	}

	private void say(MinecraftClient c, String msg) {
		if (c.player != null) c.player.sendMessage(Text.literal("[BoneBot] " + msg), false);
	}

	private void tick(MinecraftClient c) {
		while (toggleKey.wasPressed()) {
			enabled = !enabled;
			delay = 0;
			say(c, enabled ? "ON" : "OFF");
		}
		if (!enabled || c.player == null || c.interactionManager == null) return;
		if (delay > 0) { delay--; return; }

		ClientPlayerEntity p = c.player;

		if (c.currentScreen instanceof GenericContainerScreen screen) {
			noScreenTicks = 0;
			String title = screen.getTitle().getString();
			ScreenHandler h = screen.getScreenHandler();
			int containerSize = h.slots.size() - 36; // minus player inventory (27 + 9)

			boolean buyScreen = title.contains("Buy stacks") || title.contains("Buying") || title.contains("Mob Drops");
			if (buyScreen && inventoryFull(p)) {
				stuckWithBones = true; p.closeHandledScreen(); delay = ACTION_DELAY; return;
			}
			if (title.contains("Buy stacks")) {
				int s = findBiggestStackOption(h, containerSize); // "Buy 36 stacks"
				if (s >= 0) click(c, h, s, SlotActionType.PICKUP);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Buying")) {
				int s = findByItem(h, containerSize, Items.CHEST); // chest icon next to the bone
				if (s < 0) s = findByName(h, containerSize, "stack");
				if (s >= 0) click(c, h, s, SlotActionType.PICKUP);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Mob Drops")) {
				int s = findByItem(h, containerSize, Items.BONE);
				if (s >= 0) click(c, h, s, SlotActionType.PICKUP);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Deliver Items")) {
				int moved = 0;
				for (int i = containerSize; i < h.slots.size() && moved < 3; i++) {
					if (h.getSlot(i).getStack().isOf(Items.BONE)) {
						click(c, h, i, SlotActionType.QUICK_MOVE);
						moved++;
					}
				}
				if (moved == 0) { stuckWithBones = false; p.closeHandledScreen(); } // server then opens "Confirm Delivery"
				delay = ACTION_DELAY;
			} else if (title.contains("Confirm Delivery")) {
				int s = findByName(h, containerSize, "confirm");
				if (s >= 0) click(c, h, s, SlotActionType.PICKUP);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Orders")) {
				int s = findGoodOrder(c, h, containerSize);
				if (s >= 0) {
					pageHops = 0;
					click(c, h, s, SlotActionType.PICKUP);
					delay = ACTION_DELAY * 2;
				} else {
					int nx = (pageHops < 3) ? findByName(h, containerSize, "next") : -1;
					if (nx >= 0) {
						pageHops++;
						click(c, h, nx, SlotActionType.PICKUP);
						delay = ACTION_DELAY * 3;
					} else {
						pageHops = 0;
						int rf = findByName(h, containerSize, "refresh");
						if (rf >= 0) {
							click(c, h, rf, SlotActionType.PICKUP);
							delay = RETRY_DELAY / 2;
						} else {
							p.closeHandledScreen();
							delay = RETRY_DELAY;
						}
					}
				}
			} else if (title.contains("Shop")) {
				int s = findByName(h, containerSize, "mob drops");
				if (s >= 0) click(c, h, s, SlotActionType.PICKUP);
				delay = ACTION_DELAY * 2;
			}
			return;
		}

		// no GUI open: decide what to do next
		if (c.currentScreen != null) return;
		if (++noScreenTicks < ACTION_DELAY) return;
		noScreenTicks = 0;
		if (inventoryFull(p) || (stuckWithBones && countBones(p) > 0)) {
			p.networkHandler.sendChatCommand("orders bone");
		} else {
			p.networkHandler.sendChatCommand("shop");
		}
		delay = ACTION_DELAY * 3;
	}

	private void click(MinecraftClient c, ScreenHandler h, int slot, SlotActionType type) {
		c.interactionManager.clickSlot(h.syncId, slot, 0, type, c.player);
	}

	private boolean inventoryFull(ClientPlayerEntity p) {
		return p.getInventory().getEmptySlot() == -1;
	}

	private int countBones(ClientPlayerEntity p) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack st = p.getInventory().getStack(i);
			if (st.isOf(Items.BONE)) n += st.getCount();
		}
		return n;
	}

	/** Finds the "Buy N stacks" slot with the largest N. */
	private int findBiggestStackOption(ScreenHandler h, int size) {
		Pattern pt = Pattern.compile("(\\d+)\\s*stack", Pattern.CASE_INSENSITIVE);
		int best = -1, bestN = -1;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (st.isEmpty()) continue;
			Matcher m = pt.matcher(st.getName().getString());
			if (m.find()) {
				int n = Integer.parseInt(m.group(1));
				if (n > bestN) { bestN = n; best = i; }
			}
		}
		return best;
	}

	private int findByItem(ScreenHandler h, int size, Item item) {
		for (int i = 0; i < size; i++) if (h.getSlot(i).getStack().isOf(item)) return i;
		return -1;
	}

	private int findByName(ScreenHandler h, int size, String needle) {
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (!st.isEmpty() && st.getName().getString().toLowerCase().contains(needle)) return i;
		}
		return -1;
	}

	/** Finds the best Bone order (highest price) that is >= MIN_PRICE. Ignores Bone Block / Bone Meal. */
	private int findGoodOrder(MinecraftClient c, ScreenHandler h, int size) {
		int best = -1; double bestPrice = -1;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (st.isEmpty() || !st.isOf(Items.BONE)) continue; // icon must be a real bone
			StringBuilder sb = new StringBuilder();
			for (Text t : st.getTooltip(Item.TooltipContext.DEFAULT, c.player, TooltipType.BASIC))
				sb.append(t.getString()).append('\n');
			String all = sb.toString();
			if (!ITEM_BONE.matcher(all).find()) continue;
			Matcher m = PRICE.matcher(all);
			if (!m.find()) continue;
			double v;
			try { v = Double.parseDouble(m.group(1).replace(",", "")); } catch (Exception e) { continue; }
			switch (m.group(2).toLowerCase()) {
				case "k" -> v *= 1e3; case "m" -> v *= 1e6; case "b" -> v *= 1e9; default -> {}
			}
			if (v >= MIN_PRICE && v > bestPrice) { bestPrice = v; best = i; }
		}
		return best;
	}
}
