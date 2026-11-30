package com.example.automlg.mixin;

import com.example.automlg.AutoMlg;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Entity.class)
public class EntityMixin {
    // kunci mouse selama MLG
    @Inject(method = "changeLookDirection", at = @At("HEAD"), cancellable = true)
    private void automlg$lockMouse(double deltaX, double deltaY, CallbackInfo ci) {
        if (AutoMlg.blocksLook(this, deltaX, deltaY)) ci.cancel();
    }
}
