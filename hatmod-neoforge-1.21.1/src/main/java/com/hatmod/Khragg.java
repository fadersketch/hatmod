package com.hatmod;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.LookAtPlayerGoal;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import net.minecraft.world.entity.ai.goal.RandomLookAroundGoal;
import net.minecraft.world.entity.ai.goal.RandomStrollGoal;
import net.minecraft.world.entity.ai.goal.target.HurtByTargetGoal;
import net.minecraft.world.entity.ai.util.GoalUtils;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 「Khragg」—— 开发者的化身，做彩蛋真好玩。
 *
 * <p>只能用刷怪蛋 / 指令生成，生成和真正死亡都会走原版的
 * 「加入了游戏 / 离开了游戏」系统消息。
 *
 * <p>流程：平时中立站着；被玩家打了就激怒（头顶那顶满附魔「全」帽把动手的玩家
 * 设为敌人，{@link HatAbilities} 的状态机会自动对他跑完整套蓄力 / 光柱 / 虚影）；
 * 打死玩家嘲一句；自己第一次死掉，死亡动画放完原地满血复活并换上 Teto 帽、
 * 节拍由服务端代打（全程满连击）；第二次被玩家打死才是真死亡。
 *
 * <p>走位分两段（判据见 {@link HatAbilities#mustFlee} / {@link #firing}）：
 * <ul>
 *   <li><b>躲避期</b>（蓄力 / 脑蚀非照射段）：{@link DodgeGoal} 占住移动权，和威胁
 *       保持 {@code 6~17} 格的风筝环带，一刻不停地绕圈 / 拉开，挨打立刻爆逃，
 *       被围死就闪现脱身 —— 一切为了活到光柱亮起来；</li>
 *   <li><b>光柱期</b>（照射 / 脑蚀照射窗口）：{@link PursuitGoal} 压上去打 ——
 *       加速追、拉远就蓄势突进、一直追不上就闪到身边劈一刀；</li>
 *   <li>两段之间 / 平时：原版近战 + 突进 / 跳劈（{@link DashGoal} / {@link SlamGoal}）。</li>
 * </ul>
 */
public class Khragg extends PathfinderMob {

    public static final String KEY_PROVOKE = "hatmod.khragg.provoke";
    public static final String KEY_WIN = "hatmod.khragg.win";
    public static final String KEY_REVIVE = "hatmod.khragg.revive";
    public static final String KEY_DEFEATED = "hatmod.khragg.defeated";

    private static final String TAG_ANGER = "AngerTarget";
    private static final String TAG_REVIVED = "Revived";
    private static final String TAG_EQUIPPED = "Equipped";
    private static final String TAG_ANNOUNCED = "Announced";
    private static final String TAG_HOME = "Home";

    /** 台词的收听半径（格）。 */
    private static final double TALK_RANGE = 48.0D;

    // ---------------- 走位参数 ----------------
    /** 光柱射程（格），和帽子那边 {@code HatAbilities.FLASH_RANGE} 对齐：躲出这个圈光柱就锁不到人。 */
    private static final double BEAM_RANGE = 24.0D;
    /** 风筝环带：躲避期和威胁保持在这里面 —— 不被贴脸，也稳稳留在光柱射程内。 */
    private static final double RING_IDEAL = 13.5D;
    private static final double RING_FAR = 17.0D;
    /** 贴身线：威胁进了这个距离、或者刚挨了打，立刻爆发出逃。 */
    private static final double PANIC_RANGE = 6.0D;

    // ---- 二阶段（脑蚀）专用：曲子没进照射窗口的那一大段只能躲 ----
    /**
     * 二阶段的风筝环带。比一阶段远得多：脑蚀的蓄力（不照射）段有 50 秒起步，
     * 近战 / 远程都能从容贴上来，所以干脆拉到 20 格开外；光柱有 40 格，照得到。
     */
    private static final double BRAINROT_RING_IDEAL = 20.0D;
    private static final double BRAINROT_RING_FAR = 26.0D;
    /** 二阶段的「贴脸线」：10 格内就当成要挨打了，立刻跑跳 / 闪现拉开。 */
    private static final double BRAINROT_PANIC_RANGE = 10.0D;
    /** 二阶段允许拉开的最大距离：再远就快出 40 格光柱了。 */
    private static final double BRAINROT_BEAM_LIMIT = 34.0D;

    /** 落点竖直搜索顺序：先原地、再上一步、再下 1~2 格（跳崖不做）。 */
    private static final int[] STEP_ORDER = {0, 1, -1, -2};
    /** 瞬移落点搜索范围更大：上 3、下 4 格。 */
    private static final int[] BLINK_ORDER = {0, 1, 2, 3, -1, -2, -3, -4};

    @Nullable
    private UUID angerTarget;
    private boolean revived;
    private boolean equipped;
    private boolean announced;

    /** 二阶段冲刺跳：这一跳还剩几刻、往哪个水平方向跳（见 {@link #travel}）。 */
    private int leapTicks;
    private Vec3 leapDir = Vec3.ZERO;
    /** 冲刺跳的水平速度（格/刻）：必须高于普通走位，跳出去才不会比走路慢。 */
    private static final double LEAP_SPEED = 0.55D;
    /** 一次冲刺跳保持水平速度的刻数（约 0.45 秒）。 */
    private static final int LEAP_TICKS = 9;

    /** 作战中的无限附魔金苹果：下一次允许开始吃的刻、最后一次真的挨打的刻。 */
    private long nextAppleEat = -1L;
    private long lastHurtAt = -1000L;
    /** 原版吃一个附魔金苹果要 32 刻；两个之间再隔 18 刻，看起来就是「一直在吃」。 */
    private static final long APPLE_COOLDOWN = 50L;

    // ---------------- AI 的状态（不存档的活数据） ----------------

    /** 出生点：脱战之后自己走回来，不然打完一架人就找不着了。 */
    @Nullable
    private BlockPos home;
    /** 打过他的所有东西：UUID -> 最后一次挨打的刻。只记 30 秒。 */
    private final Map<UUID, Long> aggressors = new HashMap<>();
    /** 最近一次「有活着的目标」的刻：判脱战（20 秒）。 */
    private long lastCombatTick = -1L;
    /** 追击卡住检测：10 刻一量，连续 4 次没挪窝就重寻路 / 传送。 */
    private int stuckTicks;
    private double lastX;
    private double lastZ;
    /** 突进 / 跳劈的冷却刻。 */
    private long nextSlam;
    private long nextDash;
    /** 躲避期走位 Goal：挨打时由 {@link #hurt} 拨响它的「爆逃」闹钟。 */
    @Nullable
    private DodgeGoal dodge;

    public Khragg(EntityType<? extends Khragg> type, Level level) {
        super(type, level);
        if (!level.isClientSide) {
            this.equipped = true;
            equipStageOne();
        }
    }

    public static AttributeSupplier.Builder createAttributes() {
        return PathfinderMob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 20.0D)
                .add(Attributes.ARMOR, 30.0D)
                .add(Attributes.MOVEMENT_SPEED, 0.25D)
                .add(Attributes.ATTACK_DAMAGE, 8.0D)
                .add(Attributes.FOLLOW_RANGE, 64.0D)
                .add(Attributes.KNOCKBACK_RESISTANCE, 1.0D);
    }

    @Override
    protected void registerGoals() {
        // 1) 躲避期走位（蓄力 / 脑蚀非照射段）。
        //    **必须声明 MOVE 标志**才锁得住移动权：原版 GoalSelector 是按标志抢权的，
        //    不声明标志的 Goal 谁都能插一脚。早先那版没声明，近战 Goal 和它同时在跑，
        //    每 4~10 刻就把导航改回「朝目标走」—— 于是他一头贴到人脸上站着空挥
        //    （doHurtTarget 在躲避期不出手），就是「站桩挨打不逃跑」。
        this.dodge = new DodgeGoal();
        this.goalSelector.addGoal(1, this.dodge);
        // 2) 跳劈横扫：够得着 / 被围住就先砸，优先级压在追击之上
        this.goalSelector.addGoal(2, new SlamGoal());
        // 3) 光柱期：乘胜追击（追、突进、闪身、出剑）
        this.goalSelector.addGoal(3, new PursuitGoal());
        // 3) 平时拉远了突进（和上一条的启用条件互斥：一个只在光柱期，一个只在非光柱期）
        this.goalSelector.addGoal(3, new DashGoal());
        // 4) 常规近战
        this.goalSelector.addGoal(4, new MeleeAttackGoal(this, 1.05D, true));
        // 5) 打完了自己走回出生点
        this.goalSelector.addGoal(6, new ReturnHomeGoal());
        this.goalSelector.addGoal(7, new RandomStrollGoal(this, 0.6D, 60));
        this.goalSelector.addGoal(9, new LookAtPlayerGoal(this, Player.class, 8.0F));
        this.goalSelector.addGoal(10, new RandomLookAroundGoal(this));
        // 中立生物同款索敌：谁打我就追谁。
        // 例外：Promaid 的「枪弹天使」。她把他打了也不还手 —— 她不是他的敌人，
        // 帽子那边（HatAbilities#isEnemy）早就把她排除了，这里把最后一条路也堵死。
        this.targetSelector.addGoal(1, new HurtByTargetGoal(this) {
            @Override
            public boolean canUse() {
                if (Teto.isBulletAngel(Khragg.this.getLastHurtByMob())) {
                    return false;
                }
                return super.canUse();
            }
        });
    }

    @Override
    public boolean removeWhenFarAway(double distanceToClosestPlayer) {
        return false;
    }

    @Override
    public void checkDespawn() {
    }

    @Override
    public boolean isPushable() {
        return false;
    }

    // ------------------------------------------------------------------
    // 装备与开场
    // ------------------------------------------------------------------

    @Override
    public void tick() {
        super.tick();
        if (!(this.level() instanceof ServerLevel level)) {
            return;
        }
        if (!this.announced) {
            this.announced = true;
            this.setPersistenceRequired();
            announce(true);
        }
        if (!this.equipped || this.getMainHandItem().isEmpty()) {
            this.equipped = true;
            equipStageOne();
        }
        long now = level.getGameTime();
        if (this.home == null) {
            this.home = this.blockPosition();
        }
        // 多目标：每 10 刻按「谁近 / 谁刚打我 / 玩家优先」重挑一次。
        // 以前是「最后一个打我的人」独占仇恨 —— 另一个人贴脸打他都没反应，
        // 而且不管谁在跑远，只会追着那一个不放。
        if (now % 10L == 0L) {
            this.chooseTarget(level, now);
        }
        Player target = angerPlayer(level);
        if (target != null) {
            this.setTarget(target);
            this.lastCombatTick = now;
        } else if (this.angerTarget != null && now - this.lastCombatTick > 20L * 20L) {
            // 目标死了 / 下线 / 换维度了：20 秒没交手就彻底脱战，走回出生点
            this.angerTarget = null;
            this.setTarget(null);
        }
        // 目标已经躺下：别对着尸体挥剑
        if (this.getTarget() != null && !this.getTarget().isAlive()) {
            this.setTarget(null);
        }
        // 兜底：枪弹天使要是从别的路（旧存档、别的模组）被设成了目标，一律清掉
        if (this.getTarget() != null && Teto.isBulletAngel(this.getTarget())) {
            this.setTarget(null);
        }
        // 作战中的「吃不完的附魔金苹果」：副手常备，挨打就吃
        this.tickGoldenApple(level);
        // 追击兜底：目标还在，但追不上（太远 / 原地打转）—— 重寻路，再不行闪过去。
        // 躲避期 / 光柱期各有自己的走位 Goal，这里只在「平时」生效（见 combatFallback）。
        if (target != null && now % 10L == 0L) {
            this.combatFallback(level, target);
        }
    }

    private void enchantSword(ItemStack sword, ResourceKey<Enchantment> key, int level) {
        sword.enchant(this.level().registryAccess()
                .lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(key), level);
    }

    private void equipStageOne() {
        ItemStack sword = new ItemStack(Items.NETHERITE_SWORD);
        enchantSword(sword, Enchantments.SHARPNESS, 5);
        enchantSword(sword, Enchantments.KNOCKBACK, 2);
        enchantSword(sword, Enchantments.FIRE_ASPECT, 2);
        enchantSword(sword, Enchantments.LOOTING, 3);
        enchantSword(sword, Enchantments.SWEEPING_EDGE, 3);
        enchantSword(sword, Enchantments.UNBREAKING, 3);
        enchantSword(sword, Enchantments.MENDING, 1);
        this.setItemSlot(EquipmentSlot.MAINHAND, sword);
        this.setDropChance(EquipmentSlot.MAINHAND, 0.0F);
        ItemStack hat = new ItemStack(HatItems.ALL_HAT.get());
        for (HatEnchants.Kind kind : HatEnchants.Kind.values()) {
            hat.enchant(this.level().registryAccess()
                    .lookupOrThrow(Registries.ENCHANTMENT)
                    .getOrThrow(kind.key()), HatEnchants.MAX_LEVEL);
        }
        this.setItemSlot(EquipmentSlot.HEAD, hat);
        this.setDropChance(EquipmentSlot.HEAD, 0.0F);
        dyeBlack(EquipmentSlot.CHEST, Items.LEATHER_CHESTPLATE);
        dyeBlack(EquipmentSlot.LEGS, Items.LEATHER_LEGGINGS);
        dyeBlack(EquipmentSlot.FEET, Items.LEATHER_BOOTS);
    }

    private void dyeBlack(EquipmentSlot slot, Item item) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponents.DYED_COLOR, new DyedItemColor(0x14141A, false));
        this.setItemSlot(slot, stack);
        this.setDropChance(slot, 0.0F);
    }

    // ------------------------------------------------------------------
    // 激怒
    // ------------------------------------------------------------------

    @Override
    public boolean hurt(DamageSource source, float amount) {
        // 同类之间不互相伤害：另一个 Khragg 的剑 / 光柱 / 弹射物（主人记着是他的）一律无效
        if (source.getEntity() instanceof Khragg || source.getDirectEntity() instanceof Khragg) {
            return false;
        }
        // 枪弹天使打不动他：本体挥的、子弹 / 法术（弹射物记着主人）来的都免疫。
        // 和 Teto 同一条设定 —— 她的事玩家自己处理，谁也别替他挡枪，也别替她挨打。
        if (Teto.fromBulletAngel(source)) {
            return false;
        }
        if (this.isDeadOrDying()) {
            return false;
        }
        if (this.level() instanceof ServerLevel level
                && source.getEntity() instanceof LivingEntity attacker
                && !(attacker instanceof Player ghost && ghost.isSpectator())) {
            // 记一笔账：谁打过我。之后的索敌就从这本账里按威胁挑，
            // 不再是「最后一个摸我的人」独占。
            this.aggressors.put(attacker.getUUID(), level.getGameTime());
            this.lastCombatTick = level.getGameTime();
            // 挨了打（哪怕这一下会被帽子的闪避免掉）就让躲避期的走位立刻爆逃 ——
            // 「挨打了也不逃跑」就是从这一步开始治的。
            if (this.dodge != null) {
                this.dodge.panic(level.getGameTime());
            }
            if (attacker instanceof ServerPlayer player) {
                boolean firstTime = this.angerTarget == null;
                this.angerTarget = player.getUUID();
                this.setTarget(player);
                if (firstTime) {
                    speak(level, KEY_PROVOKE);
                }
            } else {
                // 怪打我也照样还手（玩家另算：一次只认一个，按威胁重挑）
                this.setTarget(attacker);
            }
        }
        boolean hurt = super.hurt(source, amount);
        if (hurt && this.level() instanceof ServerLevel level) {
            this.lastHurtAt = level.getGameTime();
            // 挨打那一下如果没在吃、冷却也过了：立刻开始吃（不用等下一 tick 的常驻检查）
            if (!this.isUsingItem() && level.getGameTime() >= this.nextAppleEat) {
                if (!this.getOffhandItem().is(Items.ENCHANTED_GOLDEN_APPLE)) {
                    this.setItemSlot(EquipmentSlot.OFFHAND,
                            new ItemStack(Items.ENCHANTED_GOLDEN_APPLE));
                    this.setDropChance(EquipmentSlot.OFFHAND, 0.0F);
                }
                this.startUsingItem(InteractionHand.OFF_HAND);
                this.nextAppleEat = level.getGameTime() + APPLE_COOLDOWN;
            }
        }
        return hurt;
    }

    /**
     * 二阶段的「冲刺跳」：起跳后的这几刻把水平速度按住 —— 原版寻路在腾空时不再给
     * 水平加速度，只按一下跳键反而比走路慢；这里直接维持 {@link #LEAP_SPEED}，
     * 跳出去的那一段才真的比跑快。
     */
    @Override
    public void travel(Vec3 input) {
        if (this.leapTicks > 0) {
            Vec3 dir = this.leapDir;
            this.setDeltaMovement(dir.x * LEAP_SPEED, this.getDeltaMovement().y,
                    dir.z * LEAP_SPEED);
        }
        super.travel(input);
        if (this.leapTicks > 0) {
            this.leapTicks--;
        }
    }

    /**
     * 作战中的无限附魔金苹果：副手常备一个，吃掉了下一 tick 立刻补；受伤后不断吃。
     *
     * <p>走的是原版吃东西的流程（{@link #startUsingItem}，32 刻后
     * {@code finishUsingItem}），所以吸收 IV / 生命恢复 II / 抗火 / 抗性都是金苹果
     * 自己给的，不是每刻硬塞的药水效果；副手吃空就补，永远吃不完。
     */
    private void tickGoldenApple(ServerLevel level) {
        long now = level.getGameTime();
        boolean combat = this.getTarget() != null
                || now - this.lastCombatTick <= 200L
                || now - this.lastHurtAt <= 200L;
        boolean holding = this.getOffhandItem().is(Items.ENCHANTED_GOLDEN_APPLE);
        if (!combat) {
            // 脱战收起来：副手空着也不影响主手的剑
            if (holding && !this.isUsingItem()) {
                this.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
            }
            return;
        }
        // 副手永远有一个：上一个吃掉了，这一 tick 立刻补上
        if (!holding && !this.isUsingItem()) {
            this.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.ENCHANTED_GOLDEN_APPLE));
            this.setDropChance(EquipmentSlot.OFFHAND, 0.0F);
        }
        if (this.isUsingItem()) {
            return;
        }
        // 「受伤的时候不断吃」：5 秒内挨过打、或者血没满，就继续吃
        boolean needs = now - this.lastHurtAt <= 100L || this.getHealth() < this.getMaxHealth();
        if (needs && now >= this.nextAppleEat
                && this.getOffhandItem().is(Items.ENCHANTED_GOLDEN_APPLE)) {
            this.startUsingItem(InteractionHand.OFF_HAND);
            this.nextAppleEat = now + APPLE_COOLDOWN;
        }
    }

    /**
     * 蓄力 / 待机段落只逃不打 —— 就算别的 Goal、别的模组硬把他拽到人脸上，也不出手。
     * 照射期（{@link HatAbilities#mustFlee} 为假）才正常挥剑。
     */
    @Override
    public boolean doHurtTarget(Entity target) {
        if (target instanceof Khragg) {
            return false;               // 同类之间不互相伤害
        }
        if (HatAbilities.mustFlee(this)) {
            return false;
        }
        return super.doHurtTarget(target);
    }

    /** 玩家攻击过后，头顶的「全」帽就把他认作敌人（见 {@link HatAbilities#isEnemy}）。 */
    public boolean isAngryAt(Entity entity) {
        return this.angerTarget != null && entity.getUUID().equals(this.angerTarget)
                && this.isAlive() && !this.isRemoved();
    }

    @Nullable
    private Player angerPlayer(ServerLevel level) {
        if (this.angerTarget == null) {
            return null;
        }
        Player player = level.getPlayerByUUID(this.angerTarget);
        if (player != null && player.isAlive() && !player.isSpectator() && !player.isRemoved()) {
            return player;
        }
        return null;
    }

    /**
     * 戴着脑蚀就由服务端代打节拍（见 {@link BrainrotQte#autoTapMob}）——
     * 复活返场后默认换上脑蚀，所以二阶段全程满连击；指令 / 刷怪蛋直接给他戴上时也一样。
     */
    public boolean autoBeat() {
        return this.revived || HatAbilities.hatStack(this).is(HatItems.BRAIN_HAT.get());
    }

    // ------------------------------------------------------------------
    // 死亡与复活
    // ------------------------------------------------------------------

    @Override
    public void die(DamageSource source) {
        if (this.level() instanceof ServerLevel && this.revived
                && source.getEntity() instanceof ServerPlayer) {
            speak((ServerLevel) this.level(), KEY_DEFEATED);
        }
        super.die(source);
    }

    @Override
    protected void tickDeath() {
        this.deathTime++;
        if (this.deathTime >= 20 && !this.level().isClientSide) {
            this.level().broadcastEntityEvent(this, (byte) 3);
            this.remove(Entity.RemovalReason.KILLED);
            return;
        }
        if (this.deathTime == 19 && this.level() instanceof ServerLevel level) {
            if (!this.revived) {
                reviveNow(level);
                return;
            }
            announce(false);
        }
    }

    private void reviveNow(ServerLevel level) {
        this.revived = true;
        this.dead = false;
        this.deathTime = 0;
        this.hurtTime = 0;
        this.setHealth(this.getMaxHealth());
        this.clearFire();
        this.removeAllEffects();
        ItemStack brain = new ItemStack(HatItems.BRAIN_HAT.get());
        this.setItemSlot(EquipmentSlot.HEAD, brain);
        this.setDropChance(EquipmentSlot.HEAD, 0.0F);
        speak(level, KEY_REVIVE);
        level.broadcastEntityEvent(this, EVENT_REVIVED);
        BrainrotCycle.forceStart(this);
    }

    private void announce(boolean joined) {
        MinecraftServer server = this.level().getServer();
        if (server == null) {
            return;
        }
        Component message = Component.translatable(
                        joined ? "multiplayer.player.joined" : "multiplayer.player.left",
                        this.getDisplayName())
                .withStyle(ChatFormatting.YELLOW);
        server.getPlayerList().broadcastSystemMessage(message, false);
    }

    private void speak(ServerLevel level, String key) {
        for (ServerPlayer player : level.players()) {
            if (player.distanceToSqr(this) <= TALK_RANGE * TALK_RANGE) {
                player.sendSystemMessage(Component.literal("[Khragg] ")
                        .withStyle(ChatFormatting.GOLD)
                        .append(Component.translatable(key).withStyle(ChatFormatting.WHITE)));
            }
        }
    }

    // ------------------------------------------------------------------
    // 「他打死玩家」的嘲讽
    // ------------------------------------------------------------------

    @EventBusSubscriber(modid = HatMod.MOD_ID)
    public static class KillWatcher {

        @SubscribeEvent
        public static void onPlayerDeath(LivingDeathEvent event) {
            if (event.getSource().getEntity() instanceof Khragg khragg
                    && event.getEntity() instanceof ServerPlayer
                    && khragg.isAlive()
                    && khragg.level() instanceof ServerLevel level) {
                khragg.speak(level, KEY_WIN);
            }
        }
    }

    private static final byte EVENT_REVIVED = 66;

    @Override
    public void handleEntityEvent(byte id) {
        if (id == EVENT_REVIVED) {
            this.deathTime = 0;
            this.hurtTime = 0;
            this.setHealth(this.getMaxHealth());
        } else {
            super.handleEntityEvent(id);
        }
    }

    // ==================================================================
    // AI 基础设施：索敌 / 追击 / 传送 / 视线
    // ==================================================================

    /**
     * 从「打过我的账本」里挑当前目标：越近分越低、刚打过我的分更低、玩家再压一档。
     * 这样被两个人围着打时不会只认最后一个，也不会追着一个跑远的人不放。
     */
    private void chooseTarget(ServerLevel level, long now) {
        this.aggressors.entrySet().removeIf(e -> now - e.getValue() > 600L);
        // 当前目标还活着、还打得着：给账本续期。蓄力 + 照射最长 29.4 + 8 秒，
        // 30 秒的记忆会在光柱正亮着的时候把非玩家目标忘掉 —— 目标一丢，
        // 照射期就没人可追了（玩家目标走 angerTarget，不受这条影响）。
        LivingEntity current = this.getTarget();
        if (current instanceof Khragg) {
            // 同类永远不是目标（旧存档 / 别的模组硬塞进来的也在这里清掉）
            this.setTarget(null);
            current = null;
        }
        if (current != null && current.isAlive() && !current.isRemoved()
                && !(current instanceof Player) && this.hates(current)
                && this.distanceToSqr(current) < 48.0D * 48.0D) {
            this.aggressors.put(current.getUUID(), now);
        }
        LivingEntity best = null;
        double bestScore = Double.MAX_VALUE;
        for (Map.Entry<UUID, Long> entry : this.aggressors.entrySet()) {
            if (!(level.getEntity(entry.getKey()) instanceof LivingEntity candidate)
                    || !candidate.isAlive() || candidate.isRemoved()
                    || candidate instanceof Khragg || Teto.isBulletAngel(candidate)) {
                continue;
            }
            if (candidate instanceof Player player && player.isSpectator()) {
                continue;
            }
            double distSq = candidate.distanceToSqr(this);
            if (distSq > 48.0D * 48.0D) {
                continue;
            }
            double score = Math.sqrt(distSq) + (now - entry.getValue()) * 0.25D;
            if (candidate instanceof Player) {
                score -= 12.0D;
            }
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        if (best instanceof Player player) {
            this.angerTarget = player.getUUID();
            this.setTarget(player);
        } else if (best != null) {
            this.setTarget(best);
        } else if (this.angerTarget == null && this.getTarget() != null
                && !(this.getTarget() instanceof Player) && now - this.lastCombatTick > 200L) {
            // 账本里没人了（怪死光 / 跑远了）：别对着空气挥剑
            this.setTarget(null);
        }
    }

    /**
     * 追击兜底：原版寻路碰到「跳不上去、绕不过去」的地形会一直原地蹭。
     *
     * <p>只管「平时」：躲避期要的是拉开距离（卡住由 {@link DodgeGoal} 自己闪现解决），
     * 光柱期由 {@link PursuitGoal} 全权负责（突进 + 闪身）—— 在这里把人往目标身边送，
     * 等于在蓄力期把他送回刀口上。
     */
    private void combatFallback(ServerLevel level, Player target) {
        double distSq = this.distanceToSqr(target);
        if (distSq > 96.0D * 96.0D) {
            // 96 格开外就已经不是「追击」了 —— 多半是刚被打死重生走 / 换了维度。
            // 这时候闪过去太赖，直接脱战回家。
            this.angerTarget = null;
            this.setTarget(null);
            return;
        }
        if (HatAbilities.mustFlee(this) || firing(this)) {
            return;
        }
        if (distSq > 40.0D * 40.0D) {
            this.teleportNear(level, target, 5.0D, 10.0D);
            return;
        }
        double moved = Math.abs(this.getX() - this.lastX) + Math.abs(this.getZ() - this.lastZ);
        this.lastX = this.getX();
        this.lastZ = this.getZ();
        if (distSq > 25.0D && moved < 0.1D) {
            if (++this.stuckTicks >= 4) {
                this.stuckTicks = 0;
                this.getNavigation().stop();
                if (this.getNavigation().createPath(target, 0) != null) {
                    this.getNavigation().moveTo(target, 1.25D);
                } else {
                    this.teleportNear(level, target, 5.0D, 10.0D);
                }
            }
        } else {
            this.stuckTicks = 0;
        }
    }

    /** 闪到目标身边（{@code minDist~maxDist} 格），找一个真能站的点；找不到返回 false。 */
    private boolean teleportNear(ServerLevel level, Entity target, double minDist, double maxDist) {
        for (int i = 0; i < 16; i++) {
            double angle = Math.PI * 2.0D * this.random.nextDouble();
            double dist = minDist + this.random.nextDouble() * (maxDist - minDist);
            BlockPos feet = findLanding(level,
                    Mth.floor(target.getX() + Math.cos(angle) * dist),
                    Mth.floor(target.getY()),
                    Mth.floor(target.getZ() + Math.sin(angle) * dist));
            if (feet == null) {
                continue;
            }
            blinkTo(level, Vec3.atBottomCenterOf(feet));
            return true;
        }
        return false;
    }

    /**
     * 躲避期的「闪现拉开」：往背向威胁的那半圈里找一个站得住、没闪出光柱射程的落点。
     * 被围死 / 卡墙 / 贴身又没路可走的时候用（{@link DodgeGoal} 限频 10 秒一次）。
     */
    private boolean blinkAway(ServerLevel level, LivingEntity threat, long now) {
        Vec3 self = this.position();
        // 二阶段光柱有 40 格：闪得比一阶段更远，别刚闪完又进近战距离
        boolean brainrot = BrainrotCycle.isRunning(this);
        double maxDist = brainrot ? BRAINROT_BEAM_LIMIT : BEAM_RANGE - 3.0D;
        Vec3 away = flat(threat.position().subtract(self));
        double baseAngle = away.lengthSqr() > 1.0E-4D
                ? Math.atan2(away.z, away.x)
                : this.random.nextDouble() * Math.PI * 2.0D;
        BlockPos best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 24; i++) {
            double angle = baseAngle + (this.random.nextDouble() - 0.5D) * Math.PI * 1.2D;
            double radius = (brainrot ? 9.0D : 7.0D)
                    + this.random.nextDouble() * (brainrot ? 6.0D : 5.0D);
            BlockPos feet = findLanding(level,
                    Mth.floor(self.x + Math.cos(angle) * radius),
                    Mth.floor(self.y),
                    Mth.floor(self.z + Math.sin(angle) * radius));
            if (feet == null) {
                continue;
            }
            double dist = Vec3.atBottomCenterOf(feet).distanceTo(threat.position());
            if (dist > maxDist || dist <= self.distanceTo(threat.position())) {
                continue;   // 只往更远、但还照得到的地方闪
            }
            double score = dist + this.openSides(feet) * 0.5D;
            if (score > bestScore) {
                bestScore = score;
                best = feet;
            }
        }
        if (best == null) {
            return false;
        }
        blinkTo(level, Vec3.atBottomCenterOf(best));
        return true;
    }

    /** 一次瞬移：停寻路、清动量、两头撒末影粒子、放末影人音效。 */
    private void blinkTo(ServerLevel level, Vec3 pos) {
        Vec3 origin = this.position();
        this.getNavigation().stop();
        this.teleportTo(pos.x, pos.y, pos.z);
        this.setDeltaMovement(Vec3.ZERO);
        this.resetFallDistance();
        this.hurtMarked = true;
        for (Vec3 at : new Vec3[]{origin, pos}) {
            level.sendParticles(ParticleTypes.PORTAL, at.x, at.y + 1.0D, at.z,
                    30, 0.4D, 0.7D, 0.4D, 0.25D);
        }
        level.playSound(null, pos.x, pos.y, pos.z,
                SoundEvents.ENDERMAN_TELEPORT, SoundSource.HOSTILE, 1.0F, 0.7F);
        this.lastCombatTick = level.getGameTime();
        this.lastX = this.getX();
        this.lastZ = this.getZ();
    }

    /** 从 {@code (x,y,z)} 起上下找能站人的落点：上 3、下 4 格，找不到返回 null。 */
    @Nullable
    private BlockPos findLanding(ServerLevel level, int x, int y, int z) {
        BlockPos base = new BlockPos(x, y, z);
        for (int dy : BLINK_ORDER) {
            BlockPos feet = base.above(dy);
            if (this.isSafeGround(level, feet)) {
                return feet;
            }
        }
        return null;
    }

    /** 躲避落点：只允许原地 / 上一步 / 下 1~2 格（跳崖不做）。 */
    @Nullable
    private BlockPos standableNear(ServerLevel level, int x, int y, int z) {
        BlockPos base = new BlockPos(x, y, z);
        for (int dy : STEP_ORDER) {
            BlockPos feet = base.above(dy);
            if (this.isSafeGround(level, feet)) {
                return feet;
            }
        }
        return null;
    }

    /**
     * 这里能不能站人：两格空、脚下是实心地面、不是水 / 岩浆 / 岩浆块 / 火，
     * 而且寻路本身也不讨厌这个位置（{@link GoalUtils#hasMalus} 覆盖仙人掌、细雪、
     * 岩浆、火这些「damage / danger」类）。
     */
    private boolean isSafeGround(ServerLevel level, BlockPos feet) {
        BlockPos ground = feet.below();
        if (!level.isEmptyBlock(feet) || !level.isEmptyBlock(feet.above())) {
            return false;
        }
        if (!level.getBlockState(ground).isFaceSturdy(level, ground, Direction.UP)) {
            return false;
        }
        if (!level.getFluidState(feet).isEmpty() || !level.getFluidState(ground).isEmpty()) {
            return false;
        }
        if (level.getBlockState(ground).is(Blocks.MAGMA_BLOCK)) {
            return false;
        }
        return !GoalUtils.hasMalus(this, feet);
    }

    /** 从 {@code from} 的眼睛高度到目标眼睛之间有没有遮挡（光柱 / 突进都得能过去）。 */
    private boolean hasClearShot(Vec3 from, LivingEntity target) {
        Vec3 eye = new Vec3(from.x, from.y + this.getEyeHeight(), from.z);
        HitResult hit = this.level().clip(new ClipContext(eye, target.getEyePosition(),
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, this));
        return hit.getType() == HitResult.Type.MISS;
    }

    /** 现在该不该打它：被我记过账的、正在激怒我的、帽子判定为敌的。 */
    private boolean hates(Entity entity) {
        if (entity == this || entity instanceof Khragg || Teto.isBulletAngel(entity)) {
            return false;
        }
        if (!(entity instanceof LivingEntity living) || !living.isAlive()) {
            return false;
        }
        return this.isAngryAt(entity)
                || this.aggressors.containsKey(entity.getUUID())
                || HatAbilities.isEnemy(entity, this);
    }

    /** 身边 {@code radius} 格内有多少「该打的」。 */
    private int countEnemiesAround(double radius) {
        return this.level().getEntitiesOfClass(LivingEntity.class,
                this.getBoundingBox().inflate(radius), this::hates).size();
    }

    /**
     * 现在该躲 / 该追的那一个：自己的索敌目标；没有目标（比如怪先动的手还没落地）
     * 就退而取帽子认定的最近敌人 —— 躲避期不能因为「没设 target」就傻站着。
     */
    @Nullable
    private LivingEntity threat() {
        LivingEntity target = this.getTarget();
        if (target != null && target.isAlive() && !target.isRemoved()
                && !(target instanceof Khragg) && !Teto.isBulletAngel(target)) {
            return target;
        }
        return HatAbilities.findNearestEnemy(this);
    }

    /** 现在是不是「光柱亮着、该压上去打」的段落：一阶段照射期，或二阶段的照射窗口。 */
    private static boolean firing(LivingEntity self) {
        if (HatAbilities.isFlashing(self)) {
            return true;
        }
        return BrainrotCycle.isRunning(self) && BrainrotCycle.beamWindow(self);
    }

    private static Vec3 flat(Vec3 v) {
        return new Vec3(v.x, 0.0D, v.z);
    }

    private static Vec3 unit(Vec3 v) {
        double len = v.length();
        return len > 1.0E-4D ? v.scale(1.0D / len) : Vec3.ZERO;
    }

    /** 这个落点四面有几面是能走出去的（0~4）：0~1 就是死角，逃命时别钻。 */
    private int openSides(BlockPos at) {
        int open = 0;
        for (Direction dir : new Direction[]{Direction.NORTH, Direction.SOUTH,
                Direction.EAST, Direction.WEST}) {
            BlockPos side = at.relative(dir);
            BlockPos sideGround = side.below();
            if (this.level().isEmptyBlock(side) && this.level().isEmptyBlock(side.above())
                    && this.level().getBlockState(sideGround)
                            .isFaceSturdy(this.level(), sideGround, Direction.UP)) {
                open++;
            }
        }
        return open;
    }

    /** 躲避期落点打分用的小容器。 */
    private static final class Spot {
        final Vec3 pos;
        final BlockPos feet;
        final double score;
        @Nullable
        final Path path;

        Spot(Vec3 pos, BlockPos feet, double score, @Nullable Path path) {
            this.pos = pos;
            this.feet = feet;
            this.score = score;
            this.path = path;
        }
    }

    // ==================================================================
    // 走位 & 招式
    // ==================================================================

    /**
     * 躲避期走位（蓄力期 / 脑蚀非照射段，判据见 {@link HatAbilities#mustFlee}）。
     *
     * <p>它声明了 {@link Goal.Flag#MOVE} 和 {@link Goal.Flag#LOOK} —— 原版 {@code GoalSelector}
     * 是<b>按标志锁权</b>的，没声明标志的 Goal 什么也锁不住。早先的「蓄力走位」就没声明：
     * 它和近战 Goal 同时在跑，近战每 4~10 刻把导航改回「朝目标走」，于是他一路贴到人脸上
     * 站着空挥（{@link #doHurtTarget} 在躲避期不出手）—— 这就是「站桩挨打不逃跑」的来历。
     *
     * <p>现在的走法是一圈一圈地<b>风筝</b>：
     * <ul>
     *   <li>威胁进了 {@link #PANIC_RANGE}、或者刚挨了打（{@link #hurt} 里拨的闹钟）→
     *       <b>爆发逃</b>：背向威胁挑最远的落点，移速 ×1.5；</li>
     *   <li>有箭 / 火球正朝他飞 → 顺着弹道的垂直方向<b>侧闪</b>；</li>
     *   <li>离威胁太远（出了 {@link #RING_FAR}）→ <b>往回带</b>：光柱射程只有 24 格，
     *       跑远了照不到人；</li>
     *   <li>其余时间在环带里<b>绕圈横移</b>（时不时换个绕向），一刻不停。</li>
     * </ul>
     * 落点打分还看：离别的敌人远不远、是不是死角、有没有射界、脚下是不是水 / 岩浆 /
     * 岩浆块 / 崖边。被围死、贴身又没路可走的时候<b>闪现拉开</b>（末影粒子，10 秒一次）。
     */
    class DodgeGoal extends Goal {

        private static final double ESCAPE_SPEED = 1.5D;
        private static final double ORBIT_SPEED = 1.2D;
        private static final double CLOSE_SPEED = 1.35D;
        /** 二阶段不照射的那一大段：跑得再快一档，不然长蓄力期一直在挨打。 */
        private static final double BRAINROT_ESCAPE_SPEED = 1.7D;
        private static final double BRAINROT_ORBIT_SPEED = 1.32D;
        /** 挨打后的「爆逃」持续刻。 */
        private static final long PANIC_TICKS = 24L;
        /** 闪现拉开的冷却。 */
        private static final long BLINK_COOLDOWN = 200L;
        private static final int DIR_SAMPLES = 13;
        private static final double[] RADII = {4.5D, 8.0D};

        private long nextThink;
        private long panicUntil;
        private long nextBlink;
        private long nextFlip;
        private int strafe = 1;
        private Vec3 lastDir = Vec3.ZERO;
        private double anchorX;
        private double anchorZ;
        private int stillTicks;

        DodgeGoal() {
            this.setFlags(EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK));
        }

        @Override
        public boolean canUse() {
            return Khragg.this.level() instanceof ServerLevel
                    && HatAbilities.mustFlee(Khragg.this)
                    && Khragg.this.threat() != null;
        }

        @Override
        public boolean canContinueToUse() {
            return HatAbilities.mustFlee(Khragg.this) && Khragg.this.threat() != null;
        }

        @Override
        public boolean requiresUpdateEveryTick() {
            return true;
        }

        @Override
        public void start() {
            this.nextThink = 0L;
            this.panicUntil = 0L;
            this.nextFlip = 0L;
            this.stillTicks = 0;
            this.anchorX = Khragg.this.getX();
            this.anchorZ = Khragg.this.getZ();
        }

        @Override
        public void stop() {
            Khragg.this.getNavigation().setSpeedModifier(1.0D);
        }

        /** 挨了一下（哪怕这一下被帽子的闪避免掉了）：立刻爆逃，并且换一边绕。 */
        void panic(long now) {
            // 二阶段挨一下要跑得更久：曲子没进照射窗口前，挨打就是白挨
            this.panicUntil = now + (BrainrotCycle.isRunning(Khragg.this) ? 36L : PANIC_TICKS);
            this.nextThink = 0L;
            this.strafe = -this.strafe;
        }

        @Override
        public void tick() {
            LivingEntity threat = Khragg.this.threat();
            if (threat == null || !(Khragg.this.level() instanceof ServerLevel level)) {
                return;
            }
            long now = level.getGameTime();
            // 整段都盯着威胁：光柱 / 蓄力姿势朝着他，玩家也一眼看得出他在防谁
            Khragg.this.getLookControl().setLookAt(threat, 40.0F, 40.0F);
            // 箭 / 火球要抢时间：4 刻扫一次，看到了立刻侧闪
            Vec3 arrow = now % 4L == 0L ? incoming(level) : null;
            if (arrow != null) {
                this.nextThink = 0L;
            }
            if (now >= this.nextThink) {
                this.nextThink = now + (arrow != null ? 4L : now < this.panicUntil ? 3L : 8L);
                think(level, threat, now, arrow);
            }
            // 二阶段跑跳：一边跑一边跳 —— 近战得跟着起跳才够得着，箭也更容易从脚下滑过去。
            // 注意这里给的是「冲刺跳」而不是原版 jump()：寻路腾空后不再给水平加速度，
            // 光按跳键反而比走路慢；冲刺跳由 travel() 把水平速度按住，跳出去更快。
            if (BrainrotCycle.isRunning(Khragg.this) && Khragg.this.onGround()
                    && !Khragg.this.getNavigation().isDone()
                    && Khragg.this.leapTicks <= 0) {
                long period = now < this.panicUntil ? 10L : 16L;
                if (now % period == 0L) {
                    Vec3 dir = this.lastDir.lengthSqr() > 1.0E-4D
                            ? this.lastDir : unit(flat(Khragg.this.getDeltaMovement()));
                    if (dir.lengthSqr() > 1.0E-4D) {
                        Khragg.this.leapDir = dir;
                        Khragg.this.leapTicks = LEAP_TICKS;
                        Khragg.this.setDeltaMovement(dir.x * LEAP_SPEED, 0.42D,
                                dir.z * LEAP_SPEED);
                        Khragg.this.hurtMarked = true;
                    }
                }
            }
            // 卡住检测（10 刻一量）：想走走不动就换边，贴身还卡住就闪现拉开
            if (now % 10L == 0L) {
                double moved = Math.abs(Khragg.this.getX() - this.anchorX)
                        + Math.abs(Khragg.this.getZ() - this.anchorZ);
                this.anchorX = Khragg.this.getX();
                this.anchorZ = Khragg.this.getZ();
                if (!Khragg.this.getNavigation().isDone() && moved < 0.15D) {
                    if (++this.stillTicks >= 2) {
                        this.stillTicks = 0;
                        this.strafe = -this.strafe;
                        this.nextThink = 0L;
                        Khragg.this.getNavigation().stop();
                        double blinkRange = BrainrotCycle.isRunning(Khragg.this)
                                ? BRAINROT_PANIC_RANGE + 2.0D : PANIC_RANGE + 2.0D;
                        if (Khragg.this.distanceTo(threat) < blinkRange
                                && now >= this.nextBlink && Khragg.this.blinkAway(level, threat, now)) {
                            this.nextBlink = now + BLINK_COOLDOWN;
                        }
                    }
                } else {
                    this.stillTicks = 0;
                }
            }
        }

        /** 12 格内有没有弹射体正朝他飞（弹道延长线离他不到 2.5 格）：有就返回它的水平速度方向。 */
        @Nullable
        private Vec3 incoming(ServerLevel level) {
            Vec3 body = Khragg.this.position().add(0.0D, 1.0D, 0.0D);
            for (Projectile projectile : level.getEntitiesOfClass(Projectile.class,
                    Khragg.this.getBoundingBox().inflate(12.0D))) {
                Vec3 velocity = projectile.getDeltaMovement();
                if (velocity.lengthSqr() < 0.04D) {
                    continue;
                }
                Vec3 ahead = projectile.position().add(velocity.normalize().scale(14.0D));
                if (ahead.distanceTo(body) <= 2.5D) {
                    return unit(flat(velocity));
                }
            }
            return null;
        }

        private void think(ServerLevel level, LivingEntity threat, long now, @Nullable Vec3 arrow) {
            double dist = Khragg.this.distanceTo(threat);
            Vec3 self = Khragg.this.position();
            // 二阶段（脑蚀非照射段）把整圈距离整体外推：环带 20 格、贴身线 10 格
            boolean brainrot = BrainrotCycle.isRunning(Khragg.this);
            double ringIdeal = brainrot ? BRAINROT_RING_IDEAL : RING_IDEAL;
            double ringFar = brainrot ? BRAINROT_RING_FAR : RING_FAR;
            double panicRange = brainrot ? BRAINROT_PANIC_RANGE : PANIC_RANGE;
            double beamLimit = brainrot ? BRAINROT_BEAM_LIMIT : BEAM_RANGE - 4.0D;
            Vec3 toThreat = unit(flat(threat.position().subtract(self)));
            Vec3 away = toThreat.scale(-1.0D);
            int mode;
            Vec3 baseDir;
            double spread;
            if (arrow != null) {
                // 侧闪：取弹道的垂直方向，挑同时也在远离射击者的那一边
                Vec3 side = new Vec3(-arrow.z, 0.0D, arrow.x);
                if (side.dot(away) < 0.0D) {
                    side = side.scale(-1.0D);
                }
                baseDir = unit(side);
                spread = 0.7D;
                mode = dist < panicRange ? 0 : 1;
            } else if (now < this.panicUntil || dist < panicRange) {
                baseDir = away;
                spread = 1.0D;
                mode = 0;
            } else if (dist > ringFar) {
                baseDir = toThreat;
                spread = 0.8D;
                mode = 2;
            } else {
                if (now >= this.nextFlip) {
                    this.strafe = -this.strafe;
                    this.nextFlip = now + 80L + level.getRandom().nextInt(80);
                }
                baseDir = new Vec3(-toThreat.z * this.strafe, 0.0D, toThreat.x * this.strafe);
                spread = 0.7D;
                mode = 1;
            }
            if (baseDir.lengthSqr() < 1.0E-4D) {
                // 威胁就在头顶正上方：随便挑个方向绕
                double r = level.getRandom().nextDouble() * Math.PI * 2.0D;
                baseDir = new Vec3(Math.cos(r), 0.0D, Math.sin(r));
            }
            List<LivingEntity> others = new ArrayList<>();
            for (LivingEntity other : level.getEntitiesOfClass(LivingEntity.class,
                    Khragg.this.getBoundingBox().inflate(brainrot ? 18.0D : 14.0D),
                    entity -> entity != threat && Khragg.this.hates(entity))) {
                others.add(other);
            }
            Spot spot = pickSpot(level, threat, others, baseDir, spread, mode,
                    ringIdeal, ringFar, panicRange, beamLimit);
            if (spot != null && spot.path != null) {
                double speed = mode == 0
                        ? (brainrot ? BRAINROT_ESCAPE_SPEED : ESCAPE_SPEED)
                        : mode == 1
                                ? (brainrot ? BRAINROT_ORBIT_SPEED : ORBIT_SPEED)
                                : CLOSE_SPEED;
                Khragg.this.getNavigation().moveTo(spot.path, speed);
                this.lastDir = unit(flat(spot.pos.subtract(self)));
                return;
            }
            // 没路可走（被围死 / 三面是墙）：贴身就闪现拉开
            if (dist < panicRange + 2.0D && now >= this.nextBlink
                    && Khragg.this.blinkAway(level, threat, now)) {
                this.nextBlink = now + BLINK_COOLDOWN;
            }
        }

        @Nullable
        private Spot pickSpot(ServerLevel level, LivingEntity threat, List<LivingEntity> others,
                              Vec3 baseDir, double spread, int mode,
                              double ringIdeal, double ringFar, double panicRange, double beamLimit) {
            Vec3 self = Khragg.this.position();
            double baseAngle = Math.atan2(baseDir.z, baseDir.x);
            List<Spot> spots = new ArrayList<>();
            for (int i = 0; i < DIR_SAMPLES; i++) {
                double angle = baseAngle + ((double) i / (DIR_SAMPLES - 1) - 0.5D) * spread;
                double cos = Math.cos(angle);
                double sin = Math.sin(angle);
                for (double radius : RADII) {
                    BlockPos feet = Khragg.this.standableNear(level,
                            Mth.floor(self.x + cos * radius),
                            Mth.floor(self.y),
                            Mth.floor(self.z + sin * radius));
                    if (feet == null) {
                        continue;
                    }
                    Vec3 pos = Vec3.atBottomCenterOf(feet);
                    double score = scoreSpot(level, threat, others, pos, cos, sin, baseDir, mode,
                            ringIdeal, ringFar, panicRange, beamLimit);
                    if (score > -50.0D) {
                        spots.add(new Spot(pos, feet, score, null));
                    }
                }
            }
            spots.sort((a, b) -> Double.compare(b.score, a.score));
            // 几何分只是初筛：能不能走到得寻路说了算 —— 从高到低最多试三个
            for (int i = 0; i < Math.min(3, spots.size()); i++) {
                Spot s = spots.get(i);
                Path path = Khragg.this.getNavigation().createPath(s.feet, 0);
                if (path != null) {
                    return new Spot(s.pos, s.feet, s.score, path);
                }
            }
            return null;
        }

        private double scoreSpot(ServerLevel level, LivingEntity threat, List<LivingEntity> others,
                                 Vec3 pos, double cos, double sin, Vec3 baseDir, int mode,
                                 double ringIdeal, double ringFar, double panicRange, double beamLimit) {
            double dist = pos.distanceTo(threat.position());
            double score;
            if (mode == 0) {
                // 逃：越远越好，但别逃出光柱射程
                score = Math.min(dist, ringFar) * 1.6D;
                if (dist < panicRange + 2.0D) {
                    score -= 40.0D;
                }
            } else if (mode == 1) {
                // 绕圈：留在环带正中间最舒服
                score = 10.0D - Math.abs(dist - ringIdeal) * 2.2D;
            } else {
                // 往回带：把距离压回环带，但别一头撞进贴身线
                score = dist <= ringFar - 2.0D ? 6.0D : (ringFar - dist) * 1.5D;
            }
            if (dist > beamLimit) {
                score -= 60.0D;
            }
            // 别的方向还有敌人：离它们都远一点
            for (LivingEntity other : others) {
                score += Math.min(8.0D, pos.distanceTo(other.position())) * 0.6D;
            }
            // 顺着基准方向加分；上一刻的方向也顺一手，别走两步就折返
            Vec3 dir = new Vec3(cos, 0.0D, sin);
            score += dir.dot(baseDir) * (mode == 1 ? 3.0D : 4.0D);
            if (this.lastDir.lengthSqr() > 1.0E-4D) {
                score += dir.dot(this.lastDir) * 1.5D;
            }
            BlockPos at = BlockPos.containing(pos);
            // 开阔地优先、死角扣分；蓄力一结束还得有射界
            score += Khragg.this.openSides(at) * 0.8D;
            if (Khragg.this.hasClearShot(pos, threat)) {
                score += 2.0D;
            }
            // 别离出生点越跑越远
            if (Khragg.this.home != null
                    && Khragg.this.home.distSqr(at) > 40.0D * 40.0D
                    && Khragg.this.home.distSqr(at)
                            > Khragg.this.home.distSqr(Khragg.this.blockPosition())) {
                score -= 30.0D;
            }
            return score;
        }
    }

    /**
     * 光柱期「乘胜追击」（一阶段照射期 / 脑蚀照射窗口，判据见 {@link #firing}）。
     *
     * <p>光柱是自动锁敌的，但人要跑：玩家一转身就能跑出 24 格射程。这一段的职责只有
     * 一个 —— <b>贴上去、把人留在光柱里</b>：
     * <ul>
     *   <li>追：{@code CHASE_SPEED}（在迅捷 II 之上再快一档）；</li>
     *   <li>拉远（>6 格）就先摆 8 刻架势、再 ×2.2 突进 14 刻；</li>
     *   <li>8 格开外连续 1.5 秒追不近 → <b>闪到身边</b>（末影粒子，6 秒一次）；</li>
     *   <li>贴身就出剑（12 刻一刀，比原版快一半）。</li>
     * </ul>
     */
    class PursuitGoal extends Goal {

        private static final double CHASE_SPEED = 1.6D;
        private static final double LUNGE_SPEED = 2.2D;
        private static final int LUNGE_WINDUP = 8;
        private static final int LUNGE_TICKS = 14;
        private static final long LUNGE_COOLDOWN = 70L;
        private static final long SWING_COOLDOWN = 12L;
        private static final long BLINK_COOLDOWN = 120L;

        private int windup;
        private int lunge;
        private int repath;
        private long nextLunge;
        private long nextSwing;
        private long nextBlink;
        private double lastDist = Double.MAX_VALUE;
        private int lostTicks;

        PursuitGoal() {
            this.setFlags(EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK));
        }

        @Override
        public boolean canUse() {
            return Khragg.this.level() instanceof ServerLevel
                    && firing(Khragg.this)
                    && !HatAbilities.mustFlee(Khragg.this)
                    && Khragg.this.threat() != null;
        }

        @Override
        public boolean canContinueToUse() {
            return firing(Khragg.this) && Khragg.this.threat() != null;
        }

        @Override
        public boolean requiresUpdateEveryTick() {
            return true;
        }

        @Override
        public void start() {
            this.windup = 0;
            this.lunge = 0;
            this.repath = 0;
            this.lostTicks = 0;
            this.nextLunge = Khragg.this.level().getGameTime() + 10L;
            this.nextSwing = 0L;
            this.lastDist = Double.MAX_VALUE;
        }

        @Override
        public void stop() {
            Khragg.this.getNavigation().setSpeedModifier(1.0D);
        }

        @Override
        public void tick() {
            LivingEntity threat = Khragg.this.threat();
            if (threat == null || !(Khragg.this.level() instanceof ServerLevel level)) {
                return;
            }
            long now = level.getGameTime();
            Khragg.this.getLookControl().setLookAt(threat, 40.0F, 40.0F);
            double dist = Khragg.this.distanceTo(threat);

            // 突进：先摆架势（原地扬尘），再一路加速撞过去
            if (this.windup > 0) {
                this.windup--;
                if (this.windup % 2 == 0) {
                    level.sendParticles(ParticleTypes.CLOUD, Khragg.this.getX(),
                            Khragg.this.getY() + 0.2D, Khragg.this.getZ(),
                            4, 0.35D, 0.05D, 0.35D, 0.02D);
                }
                if (this.windup == 0) {
                    level.playSound(null, Khragg.this.getX(), Khragg.this.getY(), Khragg.this.getZ(),
                            SoundEvents.WARDEN_SONIC_CHARGE, SoundSource.HOSTILE, 0.6F, 1.4F);
                    this.lunge = LUNGE_TICKS;
                }
                return;
            }
            if (this.lunge > 0) {
                this.lunge--;
                if (this.lunge % 3 == 0) {
                    Khragg.this.getNavigation().moveTo(threat, LUNGE_SPEED);
                }
                level.sendParticles(ParticleTypes.CLOUD, Khragg.this.getX(),
                        Khragg.this.getY() + 0.1D, Khragg.this.getZ(),
                        3, 0.2D, 0.05D, 0.2D, 0.04D);
            } else if (--this.repath <= 0) {
                this.repath = 4;
                Khragg.this.getNavigation().moveTo(threat, CHASE_SPEED);
            }

            // 出手：贴身就砍，比原版快一半
            if (now >= this.nextSwing && Khragg.this.isWithinMeleeAttackRange(threat)
                    && Khragg.this.getSensing().hasLineOfSight(threat)) {
                this.nextSwing = now + SWING_COOLDOWN;
                Khragg.this.swing(InteractionHand.MAIN_HAND);
                Khragg.this.doHurtTarget(threat);
            }

            // 距离拉开了：蓄势突进
            if (this.lunge <= 0 && dist > 6.0D && dist < BEAM_RANGE
                    && now >= this.nextLunge && Khragg.this.onGround()) {
                this.windup = LUNGE_WINDUP;
                this.nextLunge = now + LUNGE_COOLDOWN;
                Khragg.this.getNavigation().stop();
                return;
            }

            // 追不上（8 格开外、连续 1.5 秒距离没缩短）：闪到身边，一刀劈下来
            if (now % 10L == 0L) {
                if (dist > 8.0D && dist >= this.lastDist - 0.5D) {
                    if (++this.lostTicks >= 3 && now >= this.nextBlink) {
                        this.lostTicks = 0;
                        this.nextBlink = now + BLINK_COOLDOWN;
                        if (Khragg.this.teleportNear(level, threat, 2.0D, 3.5D)) {
                            this.nextSwing = now + 6L;   // 给人半拍反应
                            this.repath = 0;
                            this.lastDist = 3.0D;
                        }
                    }
                } else {
                    this.lostTicks = 0;
                }
                this.lastDist = dist;
            }
        }
    }

    /**
     * 「最强的矛」第一式 · 突进（平时用；光柱期由 {@link PursuitGoal} 接管）：
     * 距离拉开了先摆 0.6 秒架势，然后一路加速撞过去。
     * 走的是导航加速（不改动量），撞墙 / 撞岩浆都不会出事。
     */
    class DashGoal extends Goal {

        private int windup;
        private int lunge;

        DashGoal() {
            this.setFlags(EnumSet.of(Goal.Flag.MOVE));
        }

        @Override
        public boolean canUse() {
            LivingEntity target = Khragg.this.getTarget();
            if (target == null || !target.isAlive() || !Khragg.this.onGround()
                    || !(Khragg.this.level() instanceof ServerLevel level)) {
                return false;
            }
            if (level.getGameTime() < Khragg.this.nextDash
                    || HatAbilities.mustFlee(Khragg.this) || firing(Khragg.this)) {
                return false;
            }
            double distSq = Khragg.this.distanceToSqr(target);
            return distSq > 25.0D && distSq < 400.0D
                    && Khragg.this.hasClearShot(Khragg.this.position(), target);
        }

        @Override
        public void start() {
            this.windup = 12;
            this.lunge = 0;
            Khragg.this.getNavigation().stop();
        }

        @Override
        public boolean canContinueToUse() {
            return (this.windup > 0 || this.lunge > 0) && Khragg.this.getTarget() != null;
        }

        @Override
        public void stop() {
            Khragg.this.getNavigation().setSpeedModifier(1.0D);
        }

        @Override
        public void tick() {
            LivingEntity target = Khragg.this.getTarget();
            if (target == null || !(Khragg.this.level() instanceof ServerLevel level)) {
                return;
            }
            Khragg.this.getLookControl().setLookAt(target, 30.0F, 30.0F);
            if (this.windup > 0) {
                this.windup--;
                if (this.windup % 4 == 0) {
                    level.sendParticles(ParticleTypes.CLOUD,
                            Khragg.this.getX(), Khragg.this.getY() + 0.2D, Khragg.this.getZ(),
                            4, 0.35D, 0.05D, 0.35D, 0.02D);
                }
                if (this.windup == 0) {
                    level.playSound(null, Khragg.this.getX(), Khragg.this.getY(),
                            Khragg.this.getZ(), SoundEvents.WARDEN_SONIC_CHARGE,
                            SoundSource.HOSTILE, 0.6F, 1.4F);
                    Khragg.this.nextDash = level.getGameTime() + 160L;   // 8 秒冷却
                    this.lunge = 25;
                }
                return;
            }
            if (this.lunge > 0) {
                this.lunge--;
                if (this.lunge % 5 == 0) {
                    Khragg.this.getNavigation().moveTo(target, 1.6D);
                    level.sendParticles(ParticleTypes.CLOUD,
                            Khragg.this.getX(), Khragg.this.getY() + 0.1D, Khragg.this.getZ(),
                            3, 0.2D, 0.05D, 0.2D, 0.04D);
                }
            }
        }
    }

    /**
     * 「最强的矛」第二式 · 跳劈横扫：近身、或者被三个以上围住时跳起来砸地，
     * 落地一圈全打飞 —— 清场，也顺手把自己从包围里放出来。
     */
    class SlamGoal extends Goal {

        private static final double SWEEP_RADIUS = 4.5D;

        private boolean airborne;

        SlamGoal() {
            this.setFlags(EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK));
        }

        @Override
        public boolean canUse() {
            LivingEntity target = Khragg.this.getTarget();
            if (target == null || !target.isAlive() || !Khragg.this.onGround()
                    || !(Khragg.this.level() instanceof ServerLevel level)) {
                return false;
            }
            if (level.getGameTime() < Khragg.this.nextSlam || HatAbilities.mustFlee(Khragg.this)) {
                return false;
            }
            // 近身就砸；被围住（三个以上）也砸
            return Khragg.this.distanceToSqr(target) <= 20.25D
                    || Khragg.this.countEnemiesAround(SWEEP_RADIUS) >= 3;
        }

        @Override
        public void start() {
            this.airborne = false;
            Khragg.this.getNavigation().stop();
            Khragg.this.setDeltaMovement(Khragg.this.getDeltaMovement().x, 0.62D,
                    Khragg.this.getDeltaMovement().z);
            Khragg.this.hurtMarked = true;
            if (Khragg.this.level() instanceof ServerLevel level) {
                level.playSound(null, Khragg.this.getX(), Khragg.this.getY(), Khragg.this.getZ(),
                        SoundEvents.WARDEN_SONIC_CHARGE, SoundSource.HOSTILE, 0.5F, 0.8F);
            }
        }

        @Override
        public boolean canContinueToUse() {
            return !Khragg.this.onGround() || this.airborne;
        }

        @Override
        public void tick() {
            if (!Khragg.this.onGround()) {
                this.airborne = true;
                return;
            }
            if (!this.airborne || !(Khragg.this.level() instanceof ServerLevel level)) {
                return;
            }
            this.airborne = false;
            sweep(level);
        }

        private void sweep(ServerLevel level) {
            for (LivingEntity victim : level.getEntitiesOfClass(LivingEntity.class,
                    Khragg.this.getBoundingBox().inflate(SWEEP_RADIUS), Khragg.this::hates)) {
                victim.hurt(Khragg.this.damageSources().mobAttack(Khragg.this), 7.0F);
                Vec3 away = new Vec3(victim.getX() - Khragg.this.getX(), 0.0D,
                        victim.getZ() - Khragg.this.getZ());
                if (away.lengthSqr() > 1.0E-4D) {
                    away = away.normalize();
                    victim.push(away.x * 1.25D, 0.45D, away.z * 1.25D);
                    victim.hurtMarked = true;
                }
            }
            // 落地演出：一圈尘土 + 一声挥扫
            for (int i = 0; i < 20; i++) {
                double angle = Math.PI * 2.0D * i / 20.0D;
                level.sendParticles(ParticleTypes.CLOUD,
                        Khragg.this.getX() + Math.cos(angle) * 2.2D,
                        Khragg.this.getY() + 0.15D,
                        Khragg.this.getZ() + Math.sin(angle) * 2.2D,
                        2, 0.15D, 0.05D, 0.15D, 0.05D);
            }
            level.playSound(null, Khragg.this.getX(), Khragg.this.getY(), Khragg.this.getZ(),
                    SoundEvents.PLAYER_ATTACK_SWEEP, SoundSource.HOSTILE, 1.2F, 0.7F);
            Khragg.this.nextSlam = level.getGameTime() + 200L;   // 10 秒冷却
        }
    }

    /** 脱战后自己走回出生点。 */
    class ReturnHomeGoal extends Goal {

        ReturnHomeGoal() {
            this.setFlags(EnumSet.of(Goal.Flag.MOVE));
        }

        @Override
        public boolean canUse() {
            return Khragg.this.getTarget() == null
                    && Khragg.this.home != null
                    && Khragg.this.home.distSqr(Khragg.this.blockPosition()) > 18.0D * 18.0D;
        }

        @Override
        public void start() {
            headHome();
        }

        @Override
        public boolean canContinueToUse() {
            return Khragg.this.getTarget() == null
                    && Khragg.this.home != null
                    && Khragg.this.home.distSqr(Khragg.this.blockPosition()) > 16.0D
                    && !Khragg.this.getNavigation().isDone();
        }

        @Override
        public void tick() {
            if (Khragg.this.getNavigation().isDone()) {
                headHome();
            }
        }

        private void headHome() {
            if (Khragg.this.home != null) {
                Khragg.this.getNavigation().moveTo(Khragg.this.home.getX() + 0.5D,
                        Khragg.this.home.getY(), Khragg.this.home.getZ() + 0.5D, 0.8D);
            }
        }
    }

    // ------------------------------------------------------------------
    // 存档
    // ------------------------------------------------------------------

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        super.addAdditionalSaveData(tag);
        if (this.angerTarget != null) {
            tag.putUUID(TAG_ANGER, this.angerTarget);
        }
        tag.putBoolean(TAG_REVIVED, this.revived);
        tag.putBoolean(TAG_EQUIPPED, this.equipped);
        tag.putBoolean(TAG_ANNOUNCED, this.announced);
        if (this.home != null) {
            tag.putLong(TAG_HOME, this.home.asLong());
        }
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        this.angerTarget = tag.hasUUID(TAG_ANGER) ? tag.getUUID(TAG_ANGER) : null;
        this.revived = tag.getBoolean(TAG_REVIVED);
        this.equipped = tag.getBoolean(TAG_EQUIPPED);
        this.announced = tag.getBoolean(TAG_ANNOUNCED);
        this.home = tag.contains(TAG_HOME) ? BlockPos.of(tag.getLong(TAG_HOME)) : null;
    }
}
