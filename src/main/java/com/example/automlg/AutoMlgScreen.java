package com.example.automlg;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

public class AutoMlgScreen extends Screen {
    private final Config config;

    public AutoMlgScreen(Config config) {
        super(Text.literal("Auto MLG"));
        this.config = config;
    }

    @Override
    protected void init() {
        int left = width / 2 - 154;
        int right = width / 2 + 4;
        int top = height / 2 - 72;

        toggle(left, top, "Auto MLG", () -> config.enabled, () -> config.enabled = !config.enabled);
        toggle(left, top + 24, "MLG Daratan", () -> config.ground, () -> config.ground = !config.ground);
        toggle(left, top + 48, "MLG Elytra", () -> config.elytra, () -> config.elytra = !config.elytra);
        toggle(left, top + 72, "Ambil Air Lagi", () -> config.pickup, () -> config.pickup = !config.pickup);
        toggle(left, top + 96, "Pinjam Water", () -> config.borrow, () -> config.borrow = !config.borrow);
        toggle(left, top + 120, "Balikin Posisi", () -> config.restore, () -> config.restore = !config.restore);

        toggle(right, top, "Mouse Kekunci", () -> config.mouseLock, () -> config.mouseLock = !config.mouseLock);
        addDrawableChild(new IntSlider(right, top + 24, "Jarak Kunci Mouse", " blok",
                config.lockRange, v -> config.lockRange = v));
        addDrawableChild(new IntSlider(right, top + 48, "Prediksi Block", " blok",
                config.predictRange, v -> config.predictRange = v));
        addDrawableChild(new IntSlider(right, top + 72, "Kecepatan Kamera", "",
                config.speed, v -> config.speed = v));

        addDrawableChild(ButtonWidget.builder(Text.literal("Tutup"), button -> close())
                .dimensions(width / 2 - 75, top + 150, 150, 20).build());
    }

    private void toggle(int x, int y, String name, BooleanSupplier value, Runnable flip) {
        addDrawableChild(ButtonWidget.builder(label(name, value.getAsBoolean()), button -> {
            flip.run();
            button.setMessage(label(name, value.getAsBoolean()));
        }).dimensions(x, y, 150, 20).build());
    }

    private static Text label(String name, boolean on) {
        return Text.literal(name + ": " + (on ? "§aON" : "§cOFF"));
    }

    // slider angka 1-10
    private static class IntSlider extends SliderWidget {
        private final String name;
        private final String unit;
        private final IntConsumer setter;

        IntSlider(int x, int y, String name, String unit, int start, IntConsumer setter) {
            super(x, y, 150, 20, Text.empty(), (start - 1) / 9.0);
            this.name = name;
            this.unit = unit;
            this.setter = setter;
            updateMessage();
        }

        private int number() {
            return 1 + (int) Math.round(value * 9);
        }

        @Override
        protected void updateMessage() {
            setMessage(Text.literal(name + ": " + number() + unit));
        }

        @Override
        protected void applyValue() {
            setter.accept(number());
            value = (number() - 1) / 9.0; // pas di angka bulat
        }
    }

    // dipanggil saat menu ditutup
    @Override
    public void removed() {
        config.save();
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, height / 2 - 92, 0xFFFFFFFF);
    }
}
