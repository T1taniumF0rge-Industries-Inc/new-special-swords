package fr.customswords;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class CustomSwords implements ModInitializer {
    public static final String MOD_ID = "customswords";

    // ---- Réglages ----
    /**
     * Profil du dash : nombre de blocs parcourus à chaque tick (20 ticks = 1 seconde).
     * - 10 ticks à pleine vitesse : 11,5 blocs en 0,5 s
     * - puis ralentissement progressif sur 1,5 bloc jusqu'à l'arrêt
     * Total : 13 blocs.
     */
    static final double[] DASH_PROFILE = {
            1.15, 1.15, 1.15, 1.15, 1.15, 1.15, 1.15, 1.15, 1.15, 1.15, // 11,5 blocs
            0.60, 0.42, 0.27, 0.15, 0.06                                // 1,5 bloc, de moins en moins vite
    };
    static final int DASH_COOLDOWN = 20 * 20;   // 20 secondes
    static final int STRIKE_COOLDOWN = 15 * 20; // 15 secondes
    static final int VOID_COOLDOWN = 25 * 20;   // 25 secondes
    static final int CHANCE = 10;               // 1 chance sur 10
    static final float STRIKE_DAMAGE = 4.0f;    // 2 cœurs
    static final int DARKNESS_TICKS = 5 * 20;   // 5 secondes
    static final int WEAKNESS_TICKS = 5 * 20;   // 5 secondes (Weakness I)
    static final int HOOK_COOLDOWN = 20 * 20;   // 20 secondes
    static final double HOOK_RANGE = 15.0;      // portée du grappin en blocs
    static final int GUARDIAN_COOLDOWN = 30 * 20;  // 30 secondes
    static final int GUARDIAN_TICKS = 5 * 20;      // 5 secondes d'absorption + résistance

    static final ResourceKey<DamageType> STRIKE_DAMAGE_TYPE =
            ResourceKey.create(Registries.DAMAGE_TYPE, Identifier.fromNamespaceAndPath(MOD_ID, "strike"));

    enum SwordType { DASH, STRIKE, VOID, HOOK, GUARDIAN }

    private record DashState(Vec3 direction, int tick) {}
    private record PendingStrike(LivingEntity target, ServerPlayer attacker) {}

    private final Map<UUID, DashState> activeDashes = new HashMap<>();
    private final Set<UUID> fallProtected = new HashSet<>();
    private final Map<UUID, Long> dashCooldowns = new HashMap<>();
    private final Map<UUID, Long> strikeCooldowns = new HashMap<>();
    private final Map<UUID, Long> voidCooldowns = new HashMap<>();
    private final Map<UUID, Long> hookCooldowns = new HashMap<>();
    private final Map<UUID, Long> guardianCooldowns = new HashMap<>();
    private final Map<UUID, Long> lastUseTick = new HashMap<>();
    private final List<PendingStrike> pendingStrikes = new ArrayList<>();

    @Override
    public void onInitialize() {
        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (level.isClientSide() || !(player instanceof ServerPlayer sp)) return InteractionResult.PASS;
            return handleUse(sp, hand);
        });
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (level.isClientSide() || !(player instanceof ServerPlayer sp)) return InteractionResult.PASS;
            return handleUse(sp, hand);
        });

        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayer sp && source.is(DamageTypeTags.IS_FALL)
                    && (fallProtected.contains(sp.getUUID()) || activeDashes.containsKey(sp.getUUID()))) {
                fallProtected.remove(sp.getUUID());
                sp.fallDistance = 0;
                return false;
            }
            return true;
        });

        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamage, damageTaken, blocked) -> {
            if (blocked || !source.is(DamageTypes.PLAYER_ATTACK)) return;
            if (!(source.getEntity() instanceof ServerPlayer attacker) || source.getDirectEntity() != attacker) return;
            if (entity == attacker || !entity.isAlive()) return;
            SwordType type = typeOf(attacker.getMainHandItem());
            if (type == SwordType.STRIKE) onStrikeHit(attacker, entity);
            else if (type == SwordType.VOID) onVoidHit(attacker, entity);
        });

        ServerTickEvents.START_SERVER_TICK.register(this::tick);

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            activeDashes.remove(handler.player.getUUID());
            fallProtected.remove(handler.player.getUUID());
        });
    }

    // ------------------------------------------------------------------ utilitaires

    static SwordType typeOf(ItemStack stack) {
        if (stack.isEmpty() || !stack.is(Items.NETHERITE_SWORD)) return null;
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        CompoundTag tag = data.copyTag();
        return switch (tag.getStringOr(MOD_ID, "")) {
            case "dash" -> SwordType.DASH;
            case "strike" -> SwordType.STRIKE;
            case "void" -> SwordType.VOID;
            case "hook" -> SwordType.HOOK;
            case "guardian" -> SwordType.GUARDIAN;
            default -> null;
        };
    }

    private static long now(ServerPlayer player) {
        return player.level().getServer().getTickCount();
    }

    private static boolean ready(Map<UUID, Long> cooldowns, ServerPlayer player) {
        Long until = cooldowns.get(player.getUUID());
        return until == null || now(player) >= until;
    }

    private static void message(ServerPlayer player, String translationKey, ChatFormatting color, Object... args) {
        player.sendSystemMessage(Component.translatable(translationKey, args).withStyle(color), true);
    }

    // ------------------------------------------------------------------ Dash Sword

    private InteractionResult handleUse(ServerPlayer player, InteractionHand hand) {
        if (!player.isShiftKeyDown() || player.isSpectator()) return InteractionResult.PASS;
        ItemStack stack = player.getItemInHand(hand);
        SwordType type = typeOf(stack);
        if (type == null) return InteractionResult.PASS;
        // Un clic droit peut arriver 2 fois dans le même tick (bloc + air) : on ne le traite qu'une fois
        Long last = lastUseTick.put(player.getUUID(), now(player));
        if (last != null && last == now(player)) return InteractionResult.FAIL;
        if (type == SwordType.DASH) return tryDash(player, stack);
        if (type == SwordType.HOOK) return tryHook(player, stack);
        if (type == SwordType.GUARDIAN) return tryGuardian(player, stack);
        return InteractionResult.PASS;
    }

    private static boolean checkCooldown(Map<UUID, Long> cooldowns, ServerPlayer player, String swordKey) {
        if (ready(cooldowns, player)) return true;
        long left = cooldowns.get(player.getUUID()) - now(player);
        message(player, "message.customswords.cooldown", ChatFormatting.GRAY,
                Component.translatable(swordKey), (int) Math.ceil(left / 20.0));
        return false;
    }

    private InteractionResult tryDash(ServerPlayer player, ItemStack stack) {

        if (activeDashes.containsKey(player.getUUID())) return InteractionResult.FAIL;
        if (!checkCooldown(dashCooldowns, player, "message.customswords.sword.dash")) return InteractionResult.FAIL;

        Vec3 dir = player.getLookAngle().normalize();
        activeDashes.put(player.getUUID(), new DashState(dir, 0));
        fallProtected.add(player.getUUID());
        dashCooldowns.put(player.getUUID(), now(player) + DASH_COOLDOWN);
        player.getCooldowns().addCooldown(stack, DASH_COOLDOWN);

        ServerLevel level = (ServerLevel) player.level();
        level.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.BREEZE_WIND_CHARGE_BURST, SoundSource.PLAYERS, 1.0f, 1.2f);
        level.sendParticles(ParticleTypes.GUST, player.getX(), player.getY() + 0.5, player.getZ(),
                1, 0, 0, 0, 0);
        return InteractionResult.SUCCESS;
    }

    private void tick(MinecraftServer server) {
        // Dash : on impose la vitesse du profil à chaque tick -> mouvement régulier, pas saccadé
        Iterator<Map.Entry<UUID, DashState>> it = activeDashes.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, DashState> e = it.next();
            ServerPlayer player = server.getPlayerList().getPlayer(e.getKey());
            if (player == null || !player.isAlive()) { it.remove(); continue; }
            DashState state = e.getValue();
            player.fallDistance = 0;
            if (state.tick() < DASH_PROFILE.length) {
                double speed = DASH_PROFILE[state.tick()];
                player.setDeltaMovement(state.direction().scale(speed));
                player.hurtMarked = true;
                if (speed > 0.5) {
                    ((ServerLevel) player.level()).sendParticles(ParticleTypes.CLOUD,
                            player.getX(), player.getY() + 0.6, player.getZ(), 2, 0.15, 0.15, 0.15, 0.0);
                }
                e.setValue(new DashState(state.direction(), state.tick() + 1));
            } else {
                // Arrêt complet après le ralentissement
                player.setDeltaMovement(Vec3.ZERO);
                player.hurtMarked = true;
                it.remove();
            }
        }

        // Protection contre les dégâts de chute jusqu'à ce qu'on retouche le sol (ou l'eau)
        Iterator<UUID> fp = fallProtected.iterator();
        while (fp.hasNext()) {
            UUID id = fp.next();
            ServerPlayer player = server.getPlayerList().getPlayer(id);
            if (player == null || !player.isAlive()) { fp.remove(); continue; }
            player.fallDistance = 0;
            if (activeDashes.containsKey(id)) continue;
            if (player.onGround() || player.isInWater() || player.isPassenger() || player.getAbilities().flying) {
                fp.remove();
            }
        }

        // Foudre de la Strike Sword (appliquée au tick suivant le coup, pour ne pas interférer avec le coup d'épée)
        if (!pendingStrikes.isEmpty()) {
            List<PendingStrike> todo = new ArrayList<>(pendingStrikes);
            pendingStrikes.clear();
            for (PendingStrike p : todo) applyStrike(p.target(), p.attacker());
        }
    }

    // ------------------------------------------------------------------ Hook Sword

    private InteractionResult tryHook(ServerPlayer player, ItemStack stack) {
        if (!checkCooldown(hookCooldowns, player, "message.customswords.sword.hook")) return InteractionResult.FAIL;

        LivingEntity target = findTarget(player, HOOK_RANGE);
        if (target == null) {
            message(player, "message.customswords.hook.no_target", ChatFormatting.GRAY);
            return InteractionResult.FAIL;
        }

        hookCooldowns.put(player.getUUID(), now(player) + HOOK_COOLDOWN);
        player.getCooldowns().addCooldown(stack, HOOK_COOLDOWN);

        // Vitesse calculée pour que la cible atterrisse à ~2 blocs devant le joueur
        Vec3 diff = player.position().subtract(target.position());
        Vec3 flat = new Vec3(diff.x, 0, diff.z);
        double dist = flat.length();
        double horizontal = Math.min(Math.max(dist - 2.0, 0.0) / 7.0, 2.5);
        Vec3 dirFlat = dist > 0.01 ? flat.normalize() : Vec3.ZERO;
        double vertical = 0.42 + Math.max(-0.3, Math.min(0.6, diff.y * 0.08));
        target.setDeltaMovement(dirFlat.scale(horizontal).add(0, vertical, 0));
        target.hurtMarked = true;

        ServerLevel level = (ServerLevel) player.level();
        Vec3 from = player.getEyePosition();
        Vec3 to = target.position().add(0, target.getBbHeight() / 2, 0);
        for (int i = 1; i <= 12; i++) {
            Vec3 pt = from.lerp(to, i / 12.0);
            level.sendParticles(ParticleTypes.CRIT, pt.x, pt.y, pt.z, 1, 0, 0, 0, 0);
        }
        level.playSound(null, target.getX(), target.getY(), target.getZ(),
                SoundEvents.FISHING_BOBBER_RETRIEVE, SoundSource.PLAYERS, 1.0f, 0.8f);
        message(player, "message.customswords.hook.caught", ChatFormatting.GOLD);
        return InteractionResult.SUCCESS;
    }

    /** Cherche l'entité vivante visée (avec une petite tolérance de visée), sans traverser les blocs. */
    private static LivingEntity findTarget(ServerPlayer player, double range) {
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getLookAngle();
        Vec3 end = eye.add(look.scale(range));
        BlockHitResult block = player.level().clip(new ClipContext(eye, end,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
        double maxDist = block.getType() == HitResult.Type.MISS ? range : block.getLocation().distanceTo(eye);
        end = eye.add(look.scale(maxDist));

        AABB search = player.getBoundingBox().expandTowards(look.scale(maxDist)).inflate(1.5);
        LivingEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (Entity e : player.level().getEntities(player, search)) {
            if (!(e instanceof LivingEntity living) || !living.isAlive() || living.isSpectator()) continue;
            if (living.isPassengerOfSameVehicle(player)) continue;
            AABB box = living.getBoundingBox().inflate(0.4);
            Vec3 hit = box.contains(eye) ? eye : box.clip(eye, end).orElse(null);
            if (hit == null) continue;
            double d = eye.distanceToSqr(hit);
            if (d < bestDist) { bestDist = d; best = living; }
        }
        return best;
    }

    // ------------------------------------------------------------------ Guardian Sword

    private InteractionResult tryGuardian(ServerPlayer player, ItemStack stack) {
        if (!checkCooldown(guardianCooldowns, player, "message.customswords.sword.guardian")) return InteractionResult.FAIL;

        guardianCooldowns.put(player.getUUID(), now(player) + GUARDIAN_COOLDOWN);
        player.getCooldowns().addCooldown(stack, GUARDIAN_COOLDOWN);

        // Absorption II = 4 cœurs jaunes ; Résistance I = -20 % de dégâts
        player.addEffect(new MobEffectInstance(MobEffects.ABSORPTION, GUARDIAN_TICKS, 1), player);
        player.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, GUARDIAN_TICKS, 0), player);

        ServerLevel level = (ServerLevel) player.level();
        level.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.BEACON_POWER_SELECT, SoundSource.PLAYERS, 1.0f, 1.3f);
        level.sendParticles(ParticleTypes.TOTEM_OF_UNDYING, player.getX(), player.getY() + 1.0, player.getZ(),
                30, 0.5, 0.8, 0.5, 0.2);
        message(player, "message.customswords.guardian.activated", ChatFormatting.BLUE);
        return InteractionResult.SUCCESS;
    }

    // ------------------------------------------------------------------ Strike Sword

    private void onStrikeHit(ServerPlayer attacker, LivingEntity target) {
        if (!ready(strikeCooldowns, attacker)) return;
        if (attacker.getRandom().nextInt(CHANCE) != 0) return;
        strikeCooldowns.put(attacker.getUUID(), now(attacker) + STRIKE_COOLDOWN);
        attacker.getCooldowns().addCooldown(attacker.getMainHandItem(), STRIKE_COOLDOWN);
        pendingStrikes.add(new PendingStrike(target, attacker));
    }

    private void applyStrike(LivingEntity target, ServerPlayer attacker) {
        if (!target.isAlive() || !(target.level() instanceof ServerLevel level)) return;

        LightningBolt bolt = EntityType.LIGHTNING_BOLT.create(level, EntitySpawnReason.TRIGGERED);
        if (bolt != null) {
            bolt.setPos(target.getX(), target.getY(), target.getZ());
            bolt.setVisualOnly(true); // visuel + son uniquement : pas de feu, pas de dégâts vanilla
            level.addFreshEntity(bolt);
        }

        // Dégâts fixes de 2 cœurs : ignorent armure, enchantements, Résistance et bouclier
        DamageSource source = new DamageSource(
                level.registryAccess().lookupOrThrow(Registries.DAMAGE_TYPE).getOrThrow(STRIKE_DAMAGE_TYPE),
                attacker);
        target.hurtServer(level, source, STRIKE_DAMAGE);
        message(attacker, "message.customswords.strike.lightning", ChatFormatting.YELLOW);
    }

    // ------------------------------------------------------------------ Void Sword

    private void onVoidHit(ServerPlayer attacker, LivingEntity target) {
        if (!ready(voidCooldowns, attacker)) return;
        if (attacker.getRandom().nextInt(CHANCE) != 0) return;
        voidCooldowns.put(attacker.getUUID(), now(attacker) + VOID_COOLDOWN);
        attacker.getCooldowns().addCooldown(attacker.getMainHandItem(), VOID_COOLDOWN);

        target.addEffect(new MobEffectInstance(MobEffects.DARKNESS, DARKNESS_TICKS, 0), attacker);
        // Weakness I : appliqué par le serveur, impossible à contourner avec un mod client
        target.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, WEAKNESS_TICKS, 0), attacker);
        ServerLevel level = (ServerLevel) target.level();
        level.playSound(null, target.getX(), target.getY(), target.getZ(),
                SoundEvents.SCULK_SHRIEKER_SHRIEK, SoundSource.PLAYERS, 0.7f, 1.0f);
        level.sendParticles(ParticleTypes.SCULK_SOUL, target.getX(), target.getY() + 1.0, target.getZ(),
                12, 0.3, 0.5, 0.3, 0.02);
        message(attacker, "message.customswords.void.darkness", ChatFormatting.DARK_PURPLE);
        if (target instanceof ServerPlayer sp) {
            message(sp, "message.customswords.void.blinded", ChatFormatting.DARK_PURPLE);
        }
    }
}
