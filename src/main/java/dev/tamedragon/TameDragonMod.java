package dev.tamedragon;

import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.entity.Entity;
import net.minecraft.entity.boss.dragon.EnderDragonEntity;
import net.minecraft.entity.boss.dragon.EnderDragonPart;
import net.minecraft.entity.boss.dragon.phase.PhaseType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Tame Dragon (Fabric 1.21.1)
 *
 *  Taming : right-click a wild Ender Dragon with Dragon's Breath bottles (5 needed).
 *  Riding : owner right-clicks with an empty hand; dragon flies where you look; sneak to dismount.
 *  Toggle : owner sneak + right-click = switch Follow / Sit.
 *  Commands (owner's dragons in your current dimension):
 *     /dragon sit        -> dragon flies to the block you are looking at and stays there
 *     /dragon sit here   -> dragon flies to where you are standing and stays there
 *     /dragon stay       -> dragon stays exactly where it is
 *     /dragon follow     -> dragon follows you again
 *
 *  State is stored as entity command tags, so it persists across saves with no extra files.
 */
public class TameDragonMod implements ModInitializer {

    private static final int BOTTLES_NEEDED = 5;
    private static final double RIDE_SPEED = 0.9;     // blocks per tick
    private static final double MOVE_SPEED = 1.2;     // max blocks per tick when flying to a spot / following
    private static final double FOLLOW_HEIGHT = 6.0;
    private static final double FOLLOW_DISTANCE = 8.0;
    private static final double SIT_Y_OFFSET = 0.0;   // raise/lower the dragon at its sit spot
    private static final double ARRIVE_THRESHOLD = 1.5; // how close counts as "arrived" at the sit spot

    private static final String TAMED = "td_tamed";
    private static final String OWNER = "td_owner:";
    private static final String MODE = "td_mode:";     // follow | sit
    private static final String POS = "td_pos:";       // x,y,z
    private static final String PROGRESS = "td_progress:";

    @Override
    public void onInitialize() {
        UseEntityCallback.EVENT.register(this::onUse);
        ServerTickEvents.END_WORLD_TICK.register(this::tickWorld);

        // The owner can't hurt their own dragon
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (entity instanceof EnderDragonEntity d && isTamed(d)
                    && source.getAttacker() instanceof PlayerEntity p && isOwner(d, p)) {
                return false;
            }
            return true;
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(CommandManager.literal("dragon")
                .then(CommandManager.literal("sit")
                    .executes(this::sitLooking)
                    .then(CommandManager.literal("here").executes(this::sitHere)))
                .then(CommandManager.literal("stay").executes(this::stay))
                .then(CommandManager.literal("follow").executes(this::follow))));
    }

    // ------------------------------------------------------------ tag helpers

    private static String tagValue(Entity e, String prefix) {
        for (String t : e.getCommandTags()) if (t.startsWith(prefix)) return t.substring(prefix.length());
        return null;
    }

    private static void setTag(Entity e, String prefix, String value) {
        for (String t : new ArrayList<>(e.getCommandTags())) if (t.startsWith(prefix)) e.removeCommandTag(t);
        e.addCommandTag(prefix + value);
    }

    private static boolean isTamed(Entity e) { return e.getCommandTags().contains(TAMED); }

    private static boolean isOwner(Entity dragon, PlayerEntity p) {
        return p.getUuidAsString().equals(tagValue(dragon, OWNER));
    }

    private static EnderDragonEntity asDragon(Entity e) {
        if (e instanceof EnderDragonPart part) return part.owner;
        return e instanceof EnderDragonEntity d ? d : null;
    }

    private static List<EnderDragonEntity> ownedDragons(ServerPlayerEntity p) {
        List<EnderDragonEntity> list = new ArrayList<>();
        for (Entity e : p.getServerWorld().iterateEntities()) {
            if (e instanceof EnderDragonEntity d && isTamed(d) && isOwner(d, p)) list.add(d);
        }
        return list;
    }

    // ------------------------------------------------------------ interaction

    private ActionResult onUse(PlayerEntity player, net.minecraft.world.World world, Hand hand,
                               Entity entity, HitResult hit) {
        EnderDragonEntity dragon = asDragon(entity);
        if (dragon == null || hand != Hand.MAIN_HAND) return ActionResult.PASS;

        ItemStack stack = player.getStackInHand(hand);

        if (world.isClient) {
            return stack.isOf(Items.DRAGON_BREATH) ? ActionResult.SUCCESS : ActionResult.PASS;
        }

        ServerWorld sw = (ServerWorld) world;
        Vec3d at = dragon.getPos();

        // ---- wild dragon: feed it to tame
        if (!isTamed(dragon)) {
            if (!stack.isOf(Items.DRAGON_BREATH)) return ActionResult.PASS;

            if (!player.getAbilities().creativeMode) {
                stack.decrement(1);
                player.getInventory().offerOrDrop(new ItemStack(Items.GLASS_BOTTLE));
            }

            int progress = 1;
            String p = tagValue(dragon, PROGRESS);
            if (p != null) progress = Integer.parseInt(p) + 1;

            sw.spawnParticles(ParticleTypes.DRAGON_BREATH, at.x, at.y + 4, at.z, 40, 2, 2, 2, 0.02);

            if (progress >= BOTTLES_NEEDED) {
                dragon.addCommandTag(TAMED);
                setTag(dragon, OWNER, player.getUuidAsString());
                setTag(dragon, MODE, "follow");
                for (String t : new ArrayList<>(dragon.getCommandTags()))
                    if (t.startsWith(PROGRESS)) dragon.removeCommandTag(t);
                dragon.setCustomName(Text.literal(player.getName().getString() + "'s Dragon")
                        .formatted(Formatting.LIGHT_PURPLE));
                dragon.setCustomNameVisible(true);
                dragon.setPersistent();
                sw.spawnParticles(ParticleTypes.HEART, at.x, at.y + 4, at.z, 60, 4, 3, 4, 0);
                sw.playSound(null, at.x, at.y, at.z, SoundEvents.ENTITY_ENDER_DRAGON_GROWL,
                        SoundCategory.HOSTILE, 4f, 1.2f);
                player.sendMessage(Text.literal("You tamed the Ender Dragon!").formatted(Formatting.GREEN), true);
            } else {
                setTag(dragon, PROGRESS, String.valueOf(progress));
                sw.playSound(null, at.x, at.y, at.z, SoundEvents.ENTITY_ENDER_DRAGON_GROWL,
                        SoundCategory.HOSTILE, 2f, 0.8f);
                player.sendMessage(Text.literal("Taming... " + progress + "/" + BOTTLES_NEEDED)
                        .formatted(Formatting.LIGHT_PURPLE), true);
            }
            return ActionResult.SUCCESS;
        }

        // ---- tamed dragon
        if (!isOwner(dragon, player)) {
            player.sendMessage(Text.literal("This dragon belongs to someone else.").formatted(Formatting.RED), true);
            return ActionResult.SUCCESS;
        }

        if (player.isSneaking()) {
            boolean nowSit = !"sit".equals(tagValue(dragon, MODE));
            if (nowSit) {
                setTag(dragon, MODE, "sit");
                setTag(dragon, POS, fmt(dragon.getPos()));
            } else {
                setTag(dragon, MODE, "follow");
            }
            player.sendMessage(Text.literal(nowSit ? "Dragon will stay here." : "Dragon will follow you.")
                    .formatted(Formatting.AQUA), true);
            return ActionResult.SUCCESS;
        }

        if (stack.isEmpty() && dragon.getPassengerList().isEmpty()) {
            player.startRiding(dragon, true);
            return ActionResult.SUCCESS;
        }
        return ActionResult.PASS;
    }

    // ------------------------------------------------------------ behaviour loop

    private void tickWorld(ServerWorld world) {
        for (Entity e : world.iterateEntities()) {
            if (e instanceof EnderDragonEntity d && isTamed(d)) tickDragon(world, d);
        }
    }

    private void tickDragon(ServerWorld world, EnderDragonEntity d) {
        // Riding: fly where the rider looks
        for (Entity passenger : d.getPassengerList()) {
            if (passenger instanceof ServerPlayerEntity rider) {
                d.getPhaseManager().setPhase(PhaseType.HOVER); // passive: no charging, no breath
                Vec3d dir = rider.getRotationVec(1f).normalize();
                moveTo(d, d.getPos().add(dir.multiply(RIDE_SPEED)), RIDE_SPEED, dir, false);
                return;
            }
        }

        String mode = tagValue(d, MODE);
        if ("sit".equals(mode)) {
            Vec3d spot = parse(tagValue(d, POS));
            if (spot == null) {
                d.getPhaseManager().setPhase(PhaseType.HOVER);
                d.setVelocity(Vec3d.ZERO);
                return;
            }

            if (d.getPos().distanceTo(spot) > ARRIVE_THRESHOLD) {
                d.getPhaseManager().setPhase(PhaseType.HOVER); // still flying in
                moveTo(d, spot, MOVE_SPEED, null, true);
            } else {
                // Settled at the spot: use the same phase the dragon switches to mid-fight
                // when it perches on the exit portal - it folds its wings in, drops its
                // head and does a slow scanning idle, which is the closest vanilla look
                // to a perched eagle. Re-setting it every tick resets its internal timer,
                // so it never accumulates enough time to transition into its fire-breath phase.
                d.getPhaseManager().setPhase(PhaseType.SITTING_SCANNING);
                d.refreshPositionAndAngles(spot.x, spot.y, spot.z, d.getYaw(), 0f);
                d.setVelocity(Vec3d.ZERO);
            }
            return;
        }

        d.getPhaseManager().setPhase(PhaseType.HOVER); // passive: no charging, no breath
        String ownerId = tagValue(d, OWNER);
        if (ownerId == null) return;
        PlayerEntity owner = world.getPlayerByUuid(UUID.fromString(ownerId));
        if (owner == null) return;

        float yawRad = (float) Math.toRadians(owner.getYaw());
        Vec3d back = new Vec3d(Math.sin(yawRad), 0, -Math.cos(yawRad)).multiply(FOLLOW_DISTANCE);
        Vec3d target = owner.getPos().add(back).add(0, FOLLOW_HEIGHT, 0);
        if (d.getPos().distanceTo(target) > 100) {
            d.refreshPositionAndAngles(target.x, target.y, target.z, d.getYaw(), 0f);
        } else {
            moveTo(d, target, MOVE_SPEED, null, true);
        }
    }

    /** Smoothly moves the dragon; overrides vanilla flight AI each tick. */
    private void moveTo(EnderDragonEntity d, Vec3d target, double maxStep, Vec3d facing, boolean ease) {
        Vec3d delta = target.subtract(d.getPos());
        double len = delta.length();
        Vec3d newPos;
        if (len < 0.05) {
            newPos = target;
        } else {
            double step = ease ? Math.min(len * 0.15, maxStep) : maxStep;
            if (ease && len < 0.5) step = len;
            newPos = d.getPos().add(delta.normalize().multiply(Math.min(step, len)));
        }

        float yaw = d.getYaw();
        Vec3d look = facing != null ? facing : (len > 1.0 ? delta : null);
        if (look != null && (look.x * look.x + look.z * look.z) > 1e-4) {
            // the dragon model faces opposite to its yaw
            yaw = (float) (MathHelper.atan2(-look.x, look.z) * 180.0 / Math.PI) + 180f;
        }
        d.refreshPositionAndAngles(newPos.x, newPos.y, newPos.z, yaw, 0f);
        d.setVelocity(Vec3d.ZERO);
    }

    // ------------------------------------------------------------ commands

    private int sitLooking(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity p = ctx.getSource().getPlayer();
        if (p == null) return 0;
        HitResult hit = p.raycast(256, 1f, false);
        if (!(hit instanceof BlockHitResult bhr) || hit.getType() != HitResult.Type.BLOCK) {
            reply(ctx, "Look at a block to tell your dragon where to sit.", Formatting.RED);
            return 0;
        }
        Vec3d spot = new Vec3d(hit.getPos().x, hit.getPos().y + SIT_Y_OFFSET, hit.getPos().z);
        return sendTo(ctx, p, spot);
    }

    private int sitHere(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity p = ctx.getSource().getPlayer();
        if (p == null) return 0;
        return sendTo(ctx, p, p.getPos().add(0, SIT_Y_OFFSET, 0));
    }

    private int sendTo(CommandContext<ServerCommandSource> ctx, ServerPlayerEntity p, Vec3d spot) {
        List<EnderDragonEntity> dragons = ownedDragons(p);
        if (dragons.isEmpty()) {
            reply(ctx, "You have no tamed dragon in this dimension.", Formatting.RED);
            return 0;
        }
        for (EnderDragonEntity d : dragons) {
            d.stopRiding();
            d.removeAllPassengers();
            setTag(d, MODE, "sit");
            setTag(d, POS, fmt(spot));
        }
        reply(ctx, "Your dragon is flying to its spot.", Formatting.AQUA);
        return 1;
    }

    private int stay(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity p = ctx.getSource().getPlayer();
        if (p == null) return 0;
        List<EnderDragonEntity> dragons = ownedDragons(p);
        if (dragons.isEmpty()) {
            reply(ctx, "You have no tamed dragon in this dimension.", Formatting.RED);
            return 0;
        }
        for (EnderDragonEntity d : dragons) {
            setTag(d, MODE, "sit");
            setTag(d, POS, fmt(d.getPos()));
        }
        reply(ctx, "Your dragon will stay put.", Formatting.AQUA);
        return 1;
    }

    private int follow(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity p = ctx.getSource().getPlayer();
        if (p == null) return 0;
        List<EnderDragonEntity> dragons = ownedDragons(p);
        if (dragons.isEmpty()) {
            reply(ctx, "You have no tamed dragon in this dimension.", Formatting.RED);
            return 0;
        }
        for (EnderDragonEntity d : dragons) setTag(d, MODE, "follow");
        reply(ctx, "Your dragon will follow you.", Formatting.AQUA);
        return 1;
    }

    private static void reply(CommandContext<ServerCommandSource> ctx, String msg, Formatting color) {
        ctx.getSource().sendFeedback(() -> Text.literal(msg).formatted(color), false);
    }

    private static String fmt(Vec3d v) { return v.x + "," + v.y + "," + v.z; }

    private static Vec3d parse(String s) {
        if (s == null) return null;
        try {
            String[] a = s.split(",");
            return new Vec3d(Double.parseDouble(a[0]), Double.parseDouble(a[1]), Double.parseDouble(a[2]));
        } catch (Exception ex) {
            return null;
        }
    }
}
