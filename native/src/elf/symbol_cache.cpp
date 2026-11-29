#include "elf/symbol_cache.h"

#include <atomic>
#include <memory>
#include <mutex>
#include <vector>

#include "common/config.h"
#include "elf/elf_image.h"

namespace vector::native {

namespace {

struct ImageCache {
    std::mutex mutex;
    std::unique_ptr<const ElfImage> current;
    std::vector<std::unique_ptr<const ElfImage>> retired;
    std::atomic<const ElfImage *> published{nullptr};
};

// Retired images remain alive because Get* returns a raw pointer whose caller may
// still be using it when ClearCache runs. Publication is atomic; ownership changes
// are serialized by the cache mutex.
ImageCache g_art_image;
ImageCache g_binder_image;
ImageCache g_linker_image;

const ElfImage *Get(ImageCache &cache, const char *path) {
    if (const auto *image = cache.published.load(std::memory_order_acquire)) {
        return image;
    }

    std::lock_guard<std::mutex> lock(cache.mutex);
    if (const auto *image = cache.published.load(std::memory_order_relaxed)) {
        return image;
    }

    auto image = std::make_unique<ElfImage>(path);
    if (!image->IsValid()) {
        return nullptr;
    }

    cache.current = std::move(image);
    const auto *published = cache.current.get();
    cache.published.store(published, std::memory_order_release);
    return published;
}

bool Clear(ImageCache &cache, const ElfImage *image_to_clear) {
    std::lock_guard<std::mutex> lock(cache.mutex);
    if (cache.current.get() != image_to_clear) {
        return false;
    }

    cache.published.store(nullptr, std::memory_order_release);
    cache.retired.push_back(std::move(cache.current));
    return true;
}

void Clear(ImageCache &cache) {
    std::lock_guard<std::mutex> lock(cache.mutex);
    cache.published.store(nullptr, std::memory_order_release);
    if (cache.current) {
        cache.retired.push_back(std::move(cache.current));
    }
}

}  // namespace

const ElfImage *ElfSymbolCache::GetArt() {
    return Get(g_art_image, kArtLibraryName);
}

const ElfImage *ElfSymbolCache::GetLibBinder() {
    return Get(g_binder_image, kBinderLibraryName);
}

const ElfImage *ElfSymbolCache::GetLinker() {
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
    Clear(g_art_image);
    Clear(g_binder_image);
    Clear(g_linker_image);
}

}  // namespace vector::native
