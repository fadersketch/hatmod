package com.hatmod.client;

import com.hatmod.HatMod;
import com.hatmod.Khragg;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.MobRenderer;
import net.minecraft.client.renderer.entity.layers.HumanoidArmorLayer;
import net.minecraft.client.renderer.entity.layers.ItemInHandLayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;

/**
 * Khragg 的渲染：玩家模型 + 「无敌少侠」皮肤，头顶那顶真「全」帽由
 * {@link ShadeHatLayer} 画（和虚影同一套），身上的黑色皮革套走原版护甲层。
 */
public class KhraggRenderer extends MobRenderer<Khragg, PlayerModel<Khragg>> {

    private static final ResourceLocation TEXTURE = HatMod.id("textures/entity/khragg.png");

    public KhraggRenderer(EntityRendererProvider.Context context) {
        super(context, new PlayerModel<>(context.bakeLayer(ModelLayers.PLAYER), false), 0.5F);
        this.addLayer(new ShadeHatLayer<>(this));
        this.addLayer(new HumanoidArmorLayer<Khragg, PlayerModel<Khragg>, HumanoidModel<Khragg>>(this,
                new HumanoidModel<>(context.bakeLayer(ModelLayers.PLAYER_INNER_ARMOR)),
                new HumanoidModel<>(context.bakeLayer(ModelLayers.PLAYER_OUTER_ARMOR)),
                context.getModelManager()));
        // MobRenderer 默认不画手持物：主手的剑 / 副手的金苹果都得自己加一层
        this.addLayer(new ItemInHandLayer<>(this, context.getItemInHandRenderer()));
    }

    /**
     * 吃东西的姿势：Khragg 走的是 MobRenderer + PlayerModel，不会经过
     * PlayerRenderer#setModelProperties —— 默认吃苹果只有物品在手里，手臂不会抬到嘴边。
     * 这里照着原版「EAT」把正在吃的那只手抬起来（副手吃就抬左手）。
     */
    @Override
    public void render(Khragg entity, float entityYaw, float partialTicks, PoseStack poseStack,
                       MultiBufferSource buffer, int packedLight) {
        PlayerModel<Khragg> model = this.getModel();
        if (entity.isUsingItem()) {
            if (entity.getUsedItemHand() == InteractionHand.OFF_HAND) {
                model.leftArmPose = HumanoidModel.ArmPose.ITEM;
                model.rightArmPose = HumanoidModel.ArmPose.EMPTY;
            } else {
                model.rightArmPose = HumanoidModel.ArmPose.ITEM;
                model.leftArmPose = HumanoidModel.ArmPose.EMPTY;
            }
        } else {
            model.leftArmPose = HumanoidModel.ArmPose.EMPTY;
            model.rightArmPose = HumanoidModel.ArmPose.EMPTY;
        }
        super.render(entity, entityYaw, partialTicks, poseStack, buffer, packedLight);
    }

    @Override
    public ResourceLocation getTextureLocation(Khragg entity) {
        return TEXTURE;
    }
}
