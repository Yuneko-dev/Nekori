package mihon.gradle.extensions

import org.gradle.api.Project
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.withType
import org.gradle.process.CommandLineArgumentProvider

private const val ROBOLECTRIC_SDK_COORDINATE =
    "org.robolectric:android-all-instrumented:13-robolectric-9030017-i7"

class RobolectricOfflineArgumentProvider(
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    val sdkJars: FileCollection,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = listOf(
        "-Drobolectric.dependency.dir=${sdkJars.singleFile.parentFile.absolutePath}",
        "-Drobolectric.offline=true",
    )
}

fun Project.configureOfflineRobolectricSdk() {
    val robolectricSdk = configurations.dependencyScope("robolectricSdk")
    val robolectricSdkClasspath = configurations.resolvable("robolectricSdkClasspath") {
        extendsFrom(robolectricSdk.get())
    }

    dependencies.add(
        robolectricSdk.name,
        (dependencies.create(ROBOLECTRIC_SDK_COORDINATE) as ExternalModuleDependency).apply {
            isTransitive = false
        },
    )

    val sdkFiles = objects.fileCollection().from(robolectricSdkClasspath)

    tasks.withType<Test>().configureEach {
        jvmArgumentProviders.add(RobolectricOfflineArgumentProvider(sdkFiles))
    }
}
