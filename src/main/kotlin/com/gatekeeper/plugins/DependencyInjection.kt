package com.gatekeeper.plugins

import com.gatekeeper.plugins.di.coreDiModule
import com.gatekeeper.plugins.di.deploymentDiModule
import com.gatekeeper.plugins.di.nginxDiModule
import com.gatekeeper.plugins.di.paymentDiModule
import com.gatekeeper.plugins.di.serviceOpsDiModule
import io.ktor.server.application.Application
import io.ktor.server.application.install
import org.koin.ktor.plugin.Koin

fun Application.configureDependencyInjection() {
    install(Koin) {
        modules(
            coreDiModule,
            deploymentDiModule,
            nginxDiModule,
            paymentDiModule,
            serviceOpsDiModule,
        )
    }
}