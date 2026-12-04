package com.nox1s.api;

import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.MaterialQuotaView;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

import java.util.Optional;
import java.util.UUID;

public interface LegendLimiterApi {
    Optional<MaterialQuotaView> getQuota(Material material);

    boolean canIssue(Material material, int amount);

    Optional<ItemStack> tryIssueItem(ItemStack stack, UUID actorUuid, String actorName, String holderDescription);

    ItemStack forceIssueItem(ItemStack stack, AcquisitionSource source, UUID actorUuid, String actorName, String holderDescription);
}
