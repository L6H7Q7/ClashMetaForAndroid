import android.databinding.tool.ext.capitalizeUS
import com.github.kr328.golang.GolangBuildTask
import com.github.kr328.golang.GolangPlugin

plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
    id("golang-android")
}

val golangSource = file("src/main/golang/native")

golang {
    sourceSets {
        create("alpha") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        create("meta") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        all {
            fileName.set("libclash.so")
            packageName.set("cfa/native")
        }
    }
}

android {
    productFlavors {
        all {
            externalNativeBuild {
                cmake {
                    arguments("-DGO_SOURCE:STRING=${golangSource}")
                    arguments("-DGO_OUTPUT:STRING=${GolangPlugin.outputDirOf(project, null, null)}")
                    arguments("-DFLAVOR_NAME:STRING=$name")
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

dependencies {
    implementation(project(":common"))

    implementation(libs.androidx.core)
    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)
}

// 修复：Android 上 Go 的 x509.SystemCertPool() 读不到任何系统根证书
// （Go 在 linux 下只找 /etc/ssl/certs/ca-certificates.crt、/etc/pki/... 这些路径，Android 上全部不存在），
// 而仓库里 component/ca/ca-certificates.crt 是 0 字节占位文件，
// 于是 ca.initializeCertPool() 得到的证书池是空的 —— 所有 HTTPS 请求都会以
// "x509: certificate signed by unknown authority" 失败（表现就是订阅链接导入不了，http 却能导入）。
// 这里在 Go 编译前把完整的 CA bundle 注入到 embed 位置，等价于官方 CI 的做法。
val caBundleSource = rootProject.file("gradle/ca-certificates.crt")
val caCertificatesDir = file("src/foss/golang/clash/component/ca")

val installCaCertificates by tasks.registering(Copy::class) {
    onlyIf { caBundleSource.exists() }
    from(caBundleSource)
    into(caCertificatesDir)
    rename { "ca-certificates.crt" }
}

afterEvaluate {
    tasks.withType(GolangBuildTask::class.java).forEach {
        it.inputs.dir(golangSource)
        // 证书内容变了也要重新编 libclash.so，否则 embed 的还是旧的空文件
        it.inputs.dir(caCertificatesDir)
        it.dependsOn(installCaCertificates)
    }
}

val abis = listOf("arm64-v8a" to "Arm64V8a", "armeabi-v7a" to "ArmeabiV7a", "x86" to "X86", "x86_64" to "X8664")

androidComponents.onVariants { variant ->
    val cmakeName = if (variant.buildType == "debug") "Debug" else "RelWithDebInfo"

    abis.forEach { (abi, goAbi) ->
        tasks.configureEach {
            if (name.startsWith("buildCMake$cmakeName[$abi]")) {
                dependsOn("externalGolangBuild${variant.name.capitalizeUS()}$goAbi")
                println("Set up dependency: $name -> externalGolangBuild${variant.name.capitalizeUS()}$goAbi")
            }
        }
    }
}