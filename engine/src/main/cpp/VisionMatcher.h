#ifndef MOONCLICKER_VISION_MATCHER_H
#define MOONCLICKER_VISION_MATCHER_H

#include <opencv2/core.hpp>
#include <array>
#include <cstdint>
#include <condition_variable>
#include <map>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

class Ocr;
struct OcrLine;

/** 找色請求的一個點：相對第一個點的位移與 `0xRRGGBB` 顏色。 */
struct ColorPoint {
    int dx = 0;
    int dy = 0;
    uint32_t rgb = 0;
};

/**
 * 一個要找的目標：模板圖片（[imagePath]）、文字（[text]）或多點顏色（[colors]），三者擇一。`roi` 用
 * **邏輯空間**座標（腳本看到的那個），影格本身就是邏輯空間。
 */
struct VisionRequest {
    std::string imagePath;      // 絕對路徑；文字、找色請求為空
    std::string text;           // 要找的文字；模板、找色請求為空
    /** 第一個點的位移是 0, 0，搜尋從它開始；模板、文字請求為空。 */
    std::vector<ColorPoint> colors;
    // 門檻用各種類自己的單位（ADR-0022），只有該種類會讀。
    double minScore = 0.8;      // 模板：TM_CCOEFF_NORMED 分數的下限
    int maxErrors = -1;         // 文字：錯字數的上限；負數表示依目標長度決定（見 defaultMaxErrors）
    int maxDiff = 16;           // 找色：最差那個點的通道差上限（0–255）
    bool exact = false;         // 文字與整行比對，而不是找子字串（見 TextMatch.h）
    double scale = 1.0;         // 比對前把影格與模板一起縮小，純粹是效能旋鈕；只用於模板
    bool gray = false;          // 只用於模板
    bool hasRoi = false;
    cv::Rect roi;               // 邏輯空間

    bool isText() const { return !text.empty(); }
    bool isColors() const { return !colors.empty(); }
};

/** 文字請求沒指定 `max_errors` 時的容錯：1–3 個字 0、4–7 個字 1、8 個字以上 2（ADR-0022）。 */
inline int defaultMaxErrors(int targetLength) {
    return targetLength >= 8 ? 2 : targetLength >= 4 ? 1 : 0;
}

/** 命中的位置。**全部都是邏輯空間座標**——可以直接餵給 input.tap。 */
struct VisionHit {
    bool found = false;
    double x = 0, y = 0;        // 左上角
    double w = 0, h = 0;
    double cx = 0, cy = 0;      // 中心點
    /**
     * 0–1、越大越像，只用於排序與顯示，不與門檻比較（ADR-0022）：模板是夾到 0 以上的比對分數，文字是
     * 1 − 錯字數 / 分母（見 TextMatch），找色是 1 − [diff] / 255。
     */
    double score = 0;
    /** 文字請求的錯字數；其他種類為 -1。 */
    int errors = -1;
    /** 找色請求最差那個點的通道差；其他種類為 -1。 */
    int diff = -1;
    /** 文字請求命中的那一整行的辨識結果。 */
    std::string text;
};

/**
 * 持有虛擬顯示最新的一張影格，並在被要求時對它跑 `cv::matchTemplate`。
 *
 * 比對不是每幀無條件執行：影格回呼只存下影格並喚醒等待者，OpenCV 只在腳本真的呼叫
 * `vision.find` / `vision.wait` 時才跑。
 *
 * 影格已經是邏輯空間（distributor 在源頭把 v 消掉，見 ADR-0017），這裡不再做任何座標轉換。
 */
class VisionMatcher {
public:
    /**
     * @param rotation VD 的 rotation（Surface.ROTATION_*，純粹是給 Lua `screen.rotation` 讀的中繼資料）。
     *   frameWidth/frameHeight 是 distributor 轉正後的影格尺寸。VD 旋轉後由 [setGeometry] 更新。
     */
    VisionMatcher(int frameWidth, int frameHeight, int rotation, std::string scriptDir);
    ~VisionMatcher();

    int rotation() const { return displayRotation; }

    /** 目標顯示器目前的邏輯尺寸，也就是影格尺寸。 */
    void logicalSize(int &width, int &height) const;

    /**
     * VD 旋轉後換成新的影格尺寸與 rotation，並丟掉目前的影格：它是轉向前的畫面，尺寸不同時還被
     * 拉伸過，不能再拿來比對。影格序號不歸零，[waitForFrameAfter] 的呼叫端照舊等「之後的影格」。
     * 只在腳本執行緒呼叫，而且不能在 [pinFrame] 期間呼叫。
     */
    void setGeometry(int width, int height, int rotation);

    /** 影格送達（由 AImageReader 的執行緒呼叫）。只複製並喚醒等待者，不做比對。 */
    void onFrame(const cv::Mat &frame);

    /** 目前的影格序號；0 表示還沒收到任何影格。 */
    uint64_t frameCounter() const;

    /**
     * 等到序號大於 [after] 的影格出現。
     * @return true 表示有新影格；false 表示逾時或已 shutdown。
     */
    bool waitForFrameAfter(uint64_t after, long timeoutMs);

    /**
     * 對最新影格比對 [requests]，回傳與其等長的結果。沒有影格時全部 found = false。
     * 有文字請求時 [ocr] 不可為 null；同一次呼叫內 `roi` 相同的文字請求共用一次辨識。
     * OCR 推論失敗會拋 std::exception，由呼叫端轉成 Lua error。
     */
    std::vector<VisionHit> match(const std::vector<VisionRequest> &requests, Ocr *ocr = nullptr);

    /**
     * 對最新影格找出 [request] 的所有命中，依 score 由高到低，至多 [kMaxHits] 個；第一個與
     * [match] 的結果相同。文字請求每一行至多一個；模板請求彼此重疊超過模板一半的只留最像的。
     */
    std::vector<VisionHit> findAll(const VisionRequest &request, Ocr *ocr = nullptr);

    static constexpr size_t kMaxHits = 100;

    /**
     * 對最新影格的 [roi] 讀文字（邏輯空間；hasRoi 為 false 時是整張）。[detect] 為 false 時把 ROI
     * 當成單一文字行直接辨識，回傳至多一項；true 時偵測所有行後逐行辨識。沒有影格或沒有字時回傳空。
     */
    std::vector<OcrLine> readText(Ocr &ocr, bool hasRoi, const cv::Rect &roi, bool detect);

    /**
     * 固定目前最新的影格：之後的 [match]、[findAll]、[readText] 都看這一張，同一區域的文字辨識
     * 也只做一次，直到 [unpinFrame]。只在腳本執行緒呼叫（vision.wait_until）。
     */
    void pinFrame();
    void unpinFrame();
    bool isFramePinned() const { return framePinned; }

    /**
     * 最新影格（固定影格時是那一張）在邏輯座標 ([x], [y]) 的顏色寫進 [rgb]（`0xRRGGBB`）。只讀一個像素，
     * 不複製影格。@return 沒有影格或座標超出影格時 false。
     */
    bool pixel(int x, int y, uint32_t &rgb);

    /** 喚醒所有等待者並讓後續等待立刻返回（停止腳本時呼叫）。 */
    void shutdown();

    /** 解析腳本相對路徑成絕對路徑。 */
    std::string resolvePath(const std::string &relative) const;

    /** 模板檔案是否讀得到——讓 Lua 端可以報出有意義的錯誤而不是靜默找不到。 */
    bool templateExists(const VisionRequest &request);

private:
    /** 文字辨識結果，鍵是 {x, y, w, h, detect}。 */
    using TextCache = std::map<std::array<int, 5>, std::vector<OcrLine>>;

    /** 最新影格的複本（固定影格時是那一張）；沒有影格時為空。 */
    cv::Mat snapshot();

    /**
     * 最新影格中 [area] 的複本（固定影格時直接切那一張，不複製），[area] 會先與影格邊界取交集；
     * [origin] 收到它在影格中的左上角。沒有影格時為空。
     */
    cv::Mat snapshotArea(bool hasArea, const cv::Rect &area, cv::Point &origin);

    /** 找色請求在 [area]（影格座標，左上角為 [origin]）內的所有命中，依 score 由高到低，至多 [limit] 個。 */
    std::vector<VisionHit> matchColors(const VisionRequest &request, const cv::Mat &area, cv::Point origin,
                                       size_t limit) const;

    /** 每個 request 的所有命中，各自依 score 由高到低，至多 [limit] 個。 */
    std::vector<std::vector<VisionHit>> matchEach(const std::vector<VisionRequest> &requests, Ocr *ocr,
                                                  size_t limit);

    /** [frame] 的 [area] 內的文字行（影格座標），先查 [cache]。 */
    const std::vector<OcrLine> &linesIn(Ocr &ocr, const cv::Mat &frame, const cv::Rect &area, bool detect,
                                        TextCache &cache);

    /** 影格中 [roi]（hasRoi 為 false 時整張）與影格邊界的交集。 */
    cv::Rect clampRoi(const cv::Mat &frame, bool hasRoi, const cv::Rect &roi) const;

    /** 取得（必要時載入並快取）已套用 gray/scale 前處理的模板。失敗回傳空 Mat。 */
    cv::Mat templateFor(const VisionRequest &request);

    // 只在腳本執行緒讀寫。
    int frameWidth;
    int frameHeight;
    int displayRotation;
    const std::string scriptDir;

    mutable std::mutex frameMutex;
    std::condition_variable frameCv;
    cv::Mat latestFrame;
    uint64_t frames = 0;
    bool stopped = false;

    std::mutex cacheMutex;
    std::unordered_map<std::string, cv::Mat> cache;

    // 固定影格只在腳本執行緒讀寫，不需要鎖。
    bool framePinned = false;
    cv::Mat pinnedFrame;
    TextCache pinnedText;
};

#endif // MOONCLICKER_VISION_MATCHER_H
