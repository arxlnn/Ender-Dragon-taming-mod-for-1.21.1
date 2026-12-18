package dev.tamedragon.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.entity.boss.dragon.EnderDragonEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Stops a tamed dragon from wrecking your base or flinging/hurting things with its wings. */
@Mixin(EnderDragonEntity.class)
public class EnderDragonEntityMixin {

    private boolean td$tamed() {
        return ((Entity) (Object) this).getCommandTags().contains("td_tamed");
    }

    @Inject(method = "destroyBlocks", at = @At("HEAD"), cancellable = true)
    private void td$noBlockBreaking(CallbackInfoReturnable<Boolean> cir) {
        if (td$tamed()) cir.setReturnValue(false);
    }

    @Inject(method = "launchLivingEntities", at = @At("HEAD"), cancellable = true)
    private void td$noLaunch(CallbackInfo ci) {
        if (td$tamed()) ci.cancel();
    }

    @Inject(method = "damageLivingEntities", at = @At("HEAD"), cancellable = true)
    private void td$noWingDamage(CallbackInfo ci) {
        if (td$tamed()) ci.cancel();
    }
}
