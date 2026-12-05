/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2020, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.integration.modules.theoneprobe;

import ae2.api.integrations.theoneprobe.TopIntegration;
import ae2.integration.modules.igtooltip.TooltipProviderRegistry;
import mcjty.theoneprobe.api.ITheOneProbe;

import java.util.ServiceLoader;
import java.util.function.Function;

@SuppressWarnings("unused")
public class TheOneProbeModule implements Function<ITheOneProbe, Void> {
    private static boolean registered;

    private static synchronized void register(ITheOneProbe input) {
        if (registered) {
            return;
        }
        registered = true;
        input.registerProbeConfigProvider(new AEConfigProvider());
        var providers = new TooltipProviderRegistry(true, true);
        input.registerProvider(new BlockEntityInfoProvider(providers));
        input.registerEntityProvider(new EntityInfoProvider(providers));
        // This class is reached only via TOP's guarded IMC callback. Never discover this service from common setup.
        for (var integration : ServiceLoader.load(TopIntegration.class, TheOneProbeModule.class.getClassLoader())) {
            integration.register(input);
        }
    }

    @Override
    public Void apply(ITheOneProbe input) {
        register(input);
        return null;
    }
}
