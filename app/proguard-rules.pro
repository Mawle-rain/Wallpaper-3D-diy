# Keep the wallpaper engine and renderer names stable in release builds.
-keep class com.example.wallpaper3d.GLWallpaperService { *; }
-keep class com.example.wallpaper3d.** extends android.opengl.GLSurfaceView$Renderer { *; }
