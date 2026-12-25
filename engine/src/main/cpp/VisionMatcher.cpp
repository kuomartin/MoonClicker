#include "VisionMatcher.h"
#include "Ocr.h"
#include "TextMatch.h"

#include <opencv2/imgproc.hpp>
#include <opencv2/imgcodecs.hpp>
#include <android/log.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <sys/stat.h>

#define VM_LOG_TAG "VisionMatcher"
#define VMLOGE(...) __android_log_print(ANDROID_LOG_ERROR, VM_LOG_TAG, __VA_ARGS__)

VisionMatcher::VisionMatcher(int frameWidth, int frameHeight, int rotation, std::string scriptDir)
        : frameWidth(frameWidth), frameHeight(frameHeight), displayRotation(rotation & 3),
          scriptDir(std::move(scriptDir)) {}

// 解構在這裡定義：TextCache 的 OcrLine 在標頭只有前置宣告。
VisionMatcher::~VisionMatcher() = default;

void VisionMatcher::logicalSize(int &width, int &height) const {
    width = frameWidth;
    height = frameHeight;
}

void VisionMatcher::setGeometry(int width, int height, int rotation) {
    frameWidth = width;
    frameHeight = height;
    displayRotation = rotation & 3;
    std::lock_guard<std::mutex> lock(frameMutex);
    latestFrame.release();
}

void VisionMatcher::onFrame(const cv::Mat &frame) {
    {
        std::lock_guard<std::mutex> lock(frameMutex);
        if (stopped) return;
        frame.copyTo(latestFrame);
        frames++;
        if (frames == 1) {
            // 只印第一張。「vision 永遠比對不到」最常見的原因是影格根本沒進來，
            // 而那和「進來了但比不中」在 log 上長得一模一樣——這行把兩者分開。
            __android_log_print(ANDROID_LOG_DEBUG, VM_LOG_TAG,
                                "First frame received: %dx%d", frame.cols, frame.rows);
        }
    }
    frameCv.notify_all();
}

uint64_t VisionMatcher::frameCounter() const {
    std::lock_guard<std::mutex> lock(frameMutex);
    return frames;
}

bool VisionMatcher::waitForFrameAfter(uint64_t after, long timeoutMs) {
    std::unique_lock<std::mutex> lock(frameMutex);
    if (stopped) return false;
    if (frames > after) return true;
    if (timeoutMs <= 0) return false;
    bool arrived = frameCv.wait_for(lock, std::chrono::milliseconds(timeoutMs),
                                    [&] { return stopped || frames > after; });
    return arrived && !stopped;
}

void VisionMatcher::shutdown() {
    {
        std::lock_guard<std::mutex> lock(frameMutex);
        stopped = true;
    }
    frameCv.notify_all();
}

std::string VisionMatcher::resolvePath(const std::string &relative) const {
    if (!relative.empty() && relative[0] == '/') return relative;
    return scriptDir + relative;
}

bool VisionMatcher::templateExists(const VisionRequest &request) {
    return !templateFor(request).empty();
}

cv::Mat VisionMatcher::templateFor(const VisionRequest &request) {
    // 快取鍵要包含前處理參數——同一張圖用不同 gray/scale 是不同的模板。
    std::string key = request.imagePath + "|" + (request.gray ? "g" : "c") + "|" +
                      std::to_string(request.scale);

    std::lock_guard<std::mutex> lock(cacheMutex);
    auto cached = cache.find(key);
    if (cached != cache.end()) return cached->second;

    cv::Mat image = cv::imread(request.imagePath, cv::IMREAD_UNCHANGED);
    if (image.empty()) {
        VMLOGE("Failed to load template image: %s", request.imagePath.c_str());
        cache[key] = cv::Mat();  // 記住失敗，不要每幀都重試讀檔
        return {};
    }

    // 模板是邏輯空間的產物，影格現在也是（distributor 已經把 v 轉正，見 ADR-0017），
    // 兩者同一個方向，不需要再轉模板去對齊。見 ADR-0013。

    // imread 讀出的是 BGR(A)，影格是 RGBA（NativeImageReader）。
    if (image.channels() == 4) {
        cv::cvtColor(image, image, cv::COLOR_BGRA2RGBA);
    } else if (image.channels() == 3) {
        cv::cvtColor(image, image, cv::COLOR_BGR2RGBA);
    } else if (image.channels() == 1) {
        cv::cvtColor(image, image, cv::COLOR_GRAY2RGBA);
    }

    if (request.gray) {
        cv::Mat grayImage;
        cv::cvtColor(image, grayImage, cv::COLOR_RGBA2GRAY);
        image = grayImage;
    }

    if (request.scale < 1.0) {
        cv::Mat resized;
        cv::resize(image, resized, cv::Size(), request.scale, request.scale, cv::INTER_AREA);
        image = resized;
    }

    cache[key] = image;
    return image;
}

cv::Mat VisionMatcher::snapshot() {
    if (framePinned) return pinnedFrame;
    std::lock_guard<std::mutex> lock(frameMutex);
    cv::Mat frame;
    latestFrame.copyTo(frame);
    return frame;
}

cv::Mat VisionMatcher::snapshotArea(bool hasArea, const cv::Rect &area, cv::Point &origin) {
    auto cut = [&](const cv::Mat &frame) -> cv::Rect {
        cv::Rect rect = clampRoi(frame, hasArea, area);
        origin = rect.tl();
        return rect;
    };
    if (framePinned) {
        if (pinnedFrame.empty()) return {};
        return pinnedFrame(cut(pinnedFrame));
    }
    std::lock_guard<std::mutex> lock(frameMutex);
    if (latestFrame.empty()) return {};
    cv::Mat copy;
    latestFrame(cut(latestFrame)).copyTo(copy);
    return copy;
}

bool VisionMatcher::pixel(int x, int y, uint32_t &rgb) {
    auto read = [&](const cv::Mat &frame) {
        if (frame.empty() || x < 0 || y < 0 || x >= frame.cols || y >= frame.rows) return false;
        const uchar *p = frame.ptr<uchar>(y) + static_cast<size_t>(x) * frame.channels();
        rgb = (uint32_t(p[0]) << 16) | (uint32_t(p[1]) << 8) | uint32_t(p[2]);
        return true;
    };
    if (framePinned) return read(pinnedFrame);
    std::lock_guard<std::mutex> lock(frameMutex);
    return read(latestFrame);
}

std::vector<VisionHit> VisionMatcher::matchColors(const VisionRequest &request, const cv::Mat &area,
                                                  cv::Point origin, size_t limit) const {
    std::vector<VisionHit> hits;
    if (area.empty() || area.channels() < 3) return hits;

    int minDx = 0, maxDx = 0, minDy = 0, maxDy = 0;
    for (const ColorPoint &point: request.colors) {
        minDx = std::min(minDx, point.dx);
        maxDx = std::max(maxDx, point.dx);
        minDy = std::min(minDy, point.dy);
        maxDy = std::max(maxDy, point.dy);
    }

    // 所有點都要落在 roi（與影格、複本）內：第一個點可以出現的範圍是 roi 往內縮掉其他點的位移。
    cv::Rect bounds(origin, area.size());
    cv::Rect roi = request.hasRoi ? (request.roi & bounds) : bounds;
    int x0 = roi.x - minDx, x1 = roi.x + roi.width - 1 - maxDx;
    int y0 = roi.y - minDy, y1 = roi.y + roi.height - 1 - maxDy;
    if (x0 > x1 || y0 > y1) return hits;

    const int channels = area.channels();
    const int maxDiff = request.maxDiff;
    // 回傳最差那個通道差；超過 maxDiff 回傳 -1。
    auto diff = [&](int x, int y, uint32_t rgb) -> int {
        const uchar *p = area.ptr<uchar>(y - origin.y) + static_cast<size_t>(x - origin.x) * channels;
        int dr = std::abs(int(p[0]) - int((rgb >> 16) & 0xff));
        int dg = std::abs(int(p[1]) - int((rgb >> 8) & 0xff));
        int db = std::abs(int(p[2]) - int(rgb & 0xff));
        int worst = std::max(dr, std::max(dg, db));
        return worst <= maxDiff ? worst : -1;
    };

    // 每個候選打包成 (最差差值, 掃描順序)：排序後同分的保持由上而下、由左而右。
    std::vector<uint64_t> candidates;
    const uint64_t width = static_cast<uint64_t>(x1 - x0 + 1);
    for (int y = y0; y <= y1; y++) {
        for (int x = x0; x <= x1; x++) {
            int worst = diff(x, y, request.colors[0].rgb);
            if (worst < 0) continue;
            for (size_t k = 1; k < request.colors.size() && worst >= 0; k++) {
                const ColorPoint &point = request.colors[k];
                int d = diff(x + point.dx, y + point.dy, point.rgb);
                worst = d < 0 ? -1 : std::max(worst, d);
            }
            if (worst < 0) continue;
            uint64_t order = static_cast<uint64_t>(y - y0) * width + static_cast<uint64_t>(x - x0);
            candidates.push_back((static_cast<uint64_t>(worst) << 48) | order);
            // 只要一個時，完全吻合的第一個就是排序後的第一個，不用再掃。
            if (limit == 1 && worst == 0) break;
        }
        if (limit == 1 && !candidates.empty() && (candidates.back() >> 48) == 0) break;
    }
    std::sort(candidates.begin(), candidates.end());

    const int w = maxDx - minDx + 1;
    const int h = maxDy - minDy + 1;
    std::vector<cv::Point> kept;
    for (uint64_t candidate: candidates) {
        if (hits.size() >= limit) break;
        uint64_t order = candidate & ((uint64_t(1) << 48) - 1);
        cv::Point anchor(x0 + static_cast<int>(order % width), y0 + static_cast<int>(order / width));
        // 與已留下的命中有任何重疊就略過。比模板嚴（模板是重疊超過一半）：實心色塊裡每個位置都
        // 一樣像，只壓掉半個框的話同一塊會再命中好幾次。
        bool overlaps = std::any_of(kept.begin(), kept.end(), [&](const cv::Point &other) {
            return std::abs(anchor.x - other.x) < w && std::abs(anchor.y - other.y) < h;
        });
        if (overlaps) continue;
        kept.push_back(anchor);

        VisionHit hit;
        hit.found = true;
        hit.x = anchor.x + minDx;
        hit.y = anchor.y + minDy;
        hit.w = w;
        hit.h = h;
        hit.cx = hit.x + w / 2.0;
        hit.cy = hit.y + h / 2.0;
        hit.diff = static_cast<int>(candidate >> 48);
        hit.score = 1.0 - hit.diff / 255.0;
        hits.push_back(hit);
    }
    return hits;
}

void VisionMatcher::pinFrame() {
    pinnedFrame = snapshot();
    framePinned = true;
}

void VisionMatcher::unpinFrame() {
    framePinned = false;
    pinnedFrame.release();
    pinnedText.clear();
}

cv::Rect VisionMatcher::clampRoi(const cv::Mat &frame, bool hasRoi, const cv::Rect &roi) const {
    cv::Rect bounds(0, 0, frame.cols, frame.rows);
    return hasRoi ? (roi & bounds) : bounds;
}

namespace {

/** 辨識是對裁切出的 ROI 做的，把框與字元位置移回影格座標。 */
void offsetLine(OcrLine &line, cv::Point offset) {
    line.box += offset;
    for (auto &span: line.spans) {
        span.first += static_cast<float>(offset.x);
        span.second += static_cast<float>(offset.x);
    }
}

/** 影格是 RGBA（NativeImageReader），PP-OCR 以 BGR 訓練。 */
cv::Mat toBgr(const cv::Mat &rgba) {
    cv::Mat bgr;
    cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
    return bgr;
}

}  // namespace

const std::vector<OcrLine> &VisionMatcher::linesIn(Ocr &ocr, const cv::Mat &frame, const cv::Rect &area,
                                                   bool detect, TextCache &textCache) {
    std::array<int, 5> key{area.x, area.y, area.width, area.height, detect ? 1 : 0};
    auto it = textCache.find(key);
    if (it != textCache.end()) return it->second;

    std::vector<OcrLine> lines;
    if (!area.empty()) {
        cv::Mat bgr = toBgr(frame(area));
        cv::Rect whole(0, 0, bgr.cols, bgr.rows);
        if (detect) {
            lines = ocr.detectAndRecognize(bgr, whole);
        } else {
            OcrLine line = ocr.recognize(bgr, whole);
            if (!line.text.empty()) lines.push_back(std::move(line));
        }
        for (auto &line: lines) offsetLine(line, area.tl());
    }
    return textCache.emplace(key, std::move(lines)).first->second;
}

std::vector<OcrLine> VisionMatcher::readText(Ocr &ocr, bool hasRoi, const cv::Rect &roi, bool detect) {
    cv::Mat frame = snapshot();
    if (frame.empty()) return {};
    TextCache local;
    return linesIn(ocr, frame, clampRoi(frame, hasRoi, roi), detect, framePinned ? pinnedText : local);
}

std::vector<VisionHit> VisionMatcher::match(const std::vector<VisionRequest> &requests, Ocr *ocr) {
    std::vector<std::vector<VisionHit>> all = matchEach(requests, ocr, 1);
    std::vector<VisionHit> hits(requests.size());
    for (size_t i = 0; i < all.size(); i++) {
        if (!all[i].empty()) hits[i] = all[i][0];
    }
    return hits;
}

std::vector<VisionHit> VisionMatcher::findAll(const VisionRequest &request, Ocr *ocr) {
    return matchEach({request}, ocr, kMaxHits)[0];
}

std::vector<std::vector<VisionHit>> VisionMatcher::matchEach(const std::vector<VisionRequest> &requests,
                                                             Ocr *ocr, size_t limit) {
    std::vector<std::vector<VisionHit>> hits(requests.size());

    // 只有找色請求時只複製它們用得到的範圍：小 roi 的找色，複製整張影格反而是主要成本。
    bool colorsOnly = std::all_of(requests.begin(), requests.end(),
                                  [](const VisionRequest &r) { return r.isColors(); });
    cv::Point origin(0, 0);
    cv::Mat frame;
    if (colorsOnly) {
        bool whole = false;
        cv::Rect area;
        for (const VisionRequest &request: requests) {
            if (!request.hasRoi) {
                whole = true;
                break;
            }
            area = area.empty() ? request.roi : (area | request.roi);
        }
        frame = snapshotArea(!whole, area, origin);
    } else {
        frame = snapshot();
    }
    if (frame.empty()) return hits;

    // 同一個 ROI 的文字辨識在這批 request 之間共用：wait_any 等多段文字時不重複推論。
    // 固定影格時跨呼叫共用。
    TextCache local;
    TextCache &textCache = framePinned ? pinnedText : local;

    auto matchTextRequest = [&](const VisionRequest &request, std::vector<VisionHit> &out) {
        cv::Rect area = clampRoi(frame, request.hasRoi, request.roi);
        std::vector<std::pair<const OcrLine *, TextMatch>> found;
        for (const auto &line: linesIn(*ocr, frame, area, true, textCache)) {
            TextMatch candidate = matchText(request.text, line.text, request.exact);
            int allowed = request.maxErrors >= 0 ? request.maxErrors : defaultMaxErrors(candidate.targetLength);
            if (candidate.targetLength > 0 && candidate.errors <= allowed) found.emplace_back(&line, candidate);
        }
        // stable：同分時留閱讀順序在前的那一行。
        std::stable_sort(found.begin(), found.end(), [](const auto &a, const auto &b) {
            return a.second.similarity > b.second.similarity;
        });
        if (found.size() > limit) found.resize(limit);

        for (const auto &[line, textMatch]: found) {
            cv::Rect box = line->spanBox(textMatch.start, textMatch.end);
            VisionHit hit;
            hit.found = true;
            hit.x = box.x;
            hit.y = box.y;
            hit.w = box.width;
            hit.h = box.height;
            hit.cx = box.x + box.width / 2.0;
            hit.cy = box.y + box.height / 2.0;
            hit.score = textMatch.similarity;
            hit.errors = textMatch.errors;
            hit.text = line->text;
            out.push_back(hit);
        }
    };

    // 同一個 scale 的縮放結果在這批 request 之間共用，灰階轉換同理。
    std::unordered_map<double, cv::Mat> scaledColor;
    std::unordered_map<double, cv::Mat> scaledGray;

    auto baseFrameFor = [&](double scale, bool gray) -> const cv::Mat & {
        auto &bucket = gray ? scaledGray : scaledColor;
        auto it = bucket.find(scale);
        if (it != bucket.end()) return it->second;

        cv::Mat scaled;
        if (scale < 1.0) {
            cv::resize(frame, scaled, cv::Size(), scale, scale, cv::INTER_LINEAR);
        } else {
            scaled = frame;
        }
        if (gray) {
            cv::Mat grayFrame;
            if (scaled.channels() == 4) {
                cv::cvtColor(scaled, grayFrame, cv::COLOR_RGBA2GRAY);
            } else if (scaled.channels() == 3) {
                cv::cvtColor(scaled, grayFrame, cv::COLOR_RGB2GRAY);
            } else {
                grayFrame = scaled;
            }
            scaled = grayFrame;
        }
        return bucket.emplace(scale, scaled).first->second;
    };

    for (size_t i = 0; i < requests.size(); i++) {
        const VisionRequest &request = requests[i];
        if (request.isColors()) {
            hits[i] = matchColors(request, frame, origin, limit);
            continue;
        }
        if (request.isText()) {
            matchTextRequest(request, hits[i]);
            continue;
        }
        cv::Mat templateImage = templateFor(request);
        if (templateImage.empty()) continue;

        const cv::Mat &base = baseFrameFor(request.scale, request.gray);
        cv::Mat target;
        int offsetX = 0;
        int offsetY = 0;

        if (request.hasRoi && request.roi.width > 0 && request.roi.height > 0) {
            // ROI 是邏輯座標，影格現在也是邏輯空間，直接套用縮放即可，不需要座標轉換。
            int x = std::max(0, static_cast<int>(request.roi.x * request.scale));
            int y = std::max(0, static_cast<int>(request.roi.y * request.scale));
            int w = std::min(static_cast<int>(request.roi.width * request.scale), base.cols - x);
            int h = std::min(static_cast<int>(request.roi.height * request.scale), base.rows - y);

            if (w < templateImage.cols || h < templateImage.rows) continue;

            target = base(cv::Rect(x, y, w, h));
            offsetX = x;
            offsetY = y;
        } else {
            target = base;
        }

        if (target.cols < templateImage.cols || target.rows < templateImage.rows) continue;

        cv::Mat result;
        cv::matchTemplate(target, templateImage, result, cv::TM_CCOEFF_NORMED);

        // 每次取最高分，再把以它為中心、模板大小的範圍壓掉，下一輪就不會在同一個目標旁邊再中。
        const cv::Rect resultBounds(0, 0, result.cols, result.rows);
        while (hits[i].size() < limit) {
            double minVal, maxVal;
            cv::Point minLoc, maxLoc;
            cv::minMaxLoc(result, &minVal, &maxVal, &minLoc, &maxLoc);
            if (maxVal < request.minScore) break;

            // 回到未縮放的影格空間——影格本身已經是邏輯空間，不需要再轉一次。
            VisionHit hit;
            hit.found = true;
            hit.x = (maxLoc.x + offsetX) / request.scale;
            hit.y = (maxLoc.y + offsetY) / request.scale;
            hit.w = templateImage.cols / request.scale;
            hit.h = templateImage.rows / request.scale;
            hit.cx = hit.x + hit.w / 2.0;
            hit.cy = hit.y + hit.h / 2.0;
            hit.score = std::max(0.0, maxVal);
            hits[i].push_back(hit);

            cv::Rect suppress(maxLoc.x - templateImage.cols / 2, maxLoc.y - templateImage.rows / 2,
                              templateImage.cols, templateImage.rows);
            result(suppress & resultBounds).setTo(-1);
        }
    }

    return hits;
}
