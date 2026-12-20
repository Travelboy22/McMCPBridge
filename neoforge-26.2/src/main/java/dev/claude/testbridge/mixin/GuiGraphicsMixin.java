package dev.claude.testbridge.mixin;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner;

import dev.claude.testbridge.BridgeHooks;

import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Records the tooltip drawn this frame (every tooltip goes through here), so mc_hover can read it as text. */
@Mixin(GuiGraphicsExtractor.class)
public abstract class GuiGraphicsMixin {
	@Inject(method = "setTooltipForNextFrameInternal", at = @At("HEAD"), require = 0)
	private void testbridge$tooltip(Font font, List<ClientTooltipComponent> components, int x, int y, ClientTooltipPositioner positioner, Identifier style, boolean replaceExisting, CallbackInfo ci) {
		BridgeHooks.onTooltip(components);
	}
}
