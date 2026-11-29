#include "elf/symbol_cache.h"

#include <atomic>
#include <memory>
#include <mutex>

#include "common/config.h"
#include "elf/elf_image.h"

namespace vector::native {

namespace {

struct ImageCache {
    std::mutex mutex;
    std::shared_ptr<const ElfImage> image;
};

ImageCache g_art_image;
ImageCache g_binder_image;
ImageCache g_linker_image;

std::shared_ptr<const ElfImage> Get(ImageCache &cache, const char *path) {
    if (auto image = std::atomic_load_explicit(&cache.image, std::memory_order_acquire)) {
        return image;
    }

    std::lock_guard<std::mutex> lock(cache.mutex);
    if (auto image = std::atomic_load_explicit(&cache.image, std::memory_order_relaxed)) {
        return image;
    }

    auto loaded = std::make_shared<ElfImage>(path);
    if (!loaded->IsValid()) {
        return nullptr;
    }

    std::shared_ptr<const ElfImage> published = std::move(loaded);
    std::atomic_store_explicit(&cache.image, published, std::memory_order_release);
    return published;
}

bool Clear(ImageCache &cache, const ElfImage *image_to_clear) {
    std::lock_guard<std::mutex> lock(cache.mutex);
    auto current = std::atomic_load_explicit(&cache.image, std::memory_order_acquire);
    if (current.get() != image_to_clear) {
        return false;
    }

    std::atomic_store_explicit(
        &cache.image, std::shared_ptr<const ElfImage>{}, std::memory_order_release);
    return true;
}

}  // namespace

std::shared_ptr<const ElfImage> ElfSymbolCache::GetArt() {
    return Get(g_art_image, kArtLibraryName);
}

std::shared_ptr<const ElfImage> ElfSymbolCache::GetLibBinder() {
    return Get(g_binder_image, kBinderLibraryName);
}

std::shared_ptr<const ElfImage> ElfSymbolCache::GetLinker() {
    return Get(g_linker_image, kLinkerPath);
}

bool ElfSymbolCache::ClearCache(const ElfImage *image_to_clear) {
    if (!image_to_clear) {
        return false;
    }
    return Clear(g_art_image, image_to_clear) ||
           Clear(g_binder_image, image_to_clear) ||
           Clear(g_linker_image, image_to_clear);
}

void ElfSymbolCache::ClearCache() {
    // Lock in a fixed order so initialization cannot interleave with the all-cache reset.
    std::lock_guard<std::mutex> art_lock(g_art_image.mutex);
    std::lock_guard<std::mutex> binder_lock(g_binder_image.mutex);
    std::lock_guard<std::mutex> linker_lock(g_linker_image.mutex);
    std::atomic_store_explicit(
        &g_art_image.image, std::shared_ptr<const ElfImage>{}, std::memory_order_release);
    std::atomic_store_explicit(
        &g_binder_image.image, std::shared_ptr<const ElfImage>{}, std::memory_order_release);
    std::atomic_store_explicit(
        &g_linker_image.image, std::shared_ptr<const ElfImage>{}, std::memory_order_release);
}

}  // namespace vector::native
