package my.noveldokusha.webview

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import my.noveldokusha.network.BrowserChallengeHandler
import javax.inject.Singleton

@InstallIn(SingletonComponent::class)
@Module
abstract class GeckoWebModule {

    @Singleton
    @Binds
    internal abstract fun bindBrowserChallengeHandler(
        impl: GeckoBrowserChallengeHandler
    ): BrowserChallengeHandler
}
