package me.cortex.jarscanner;

import java.util.List;

/**
 * Class for storing Nekodetector scan results.
 * <p>ORIGINAL SOURCE: https://github.com/MCRcortex/nekodetector</p>
 *
 * @author mica-alex (https://github.com/mica-alex)
 */
public class Results {

    /**
     * List of detections for stage 1.
     */
    private List<String> stage1Detections;

    /**
     * List of detections for stage 2.
     */
    private List<String> stage2Detections;

    /**
     * Creates a new instance of Results with the given stage 1 and stage 2 detections.
     *
     * @param stage1Detections List of detections for stage 1.
     * @param stage2Detections List of detections for stage 2.
     */
    public Results(List<String> stage1Detections, List<String> stage2Detections) {
        this(stage1Detections, stage2Detections, List.of());
    }

    /**
     * Files or classes that could not be read, so the scan did not cover them.
     */
    private final List<String> unreadable;

    /**
     * Creates results that also list what could not be read.
     *
     * @param stage1Detections List of detections for stage 1.
     * @param stage2Detections List of detections for stage 2.
     * @param unreadable       jars, or classes as {@code jar!entry}, that could not be read
     */
    public Results(List<String> stage1Detections, List<String> stage2Detections, List<String> unreadable) {
        this.stage1Detections = stage1Detections;
        this.stage2Detections = stage2Detections;
        this.unreadable = unreadable == null ? List.of() : List.copyOf(unreadable);
    }

    /**
     * Returns the jars, or classes as {@code jar!entry}, the scan could not read.
     *
     * @return never {@code null}
     */
    public List<String> getUnreadable() {
        return unreadable;
    }

    /**
     * Returns the list of detections for stage 1.
     *
     * @return List of detections for stage 1.
     */
    public List<String> getStage1Detections() {
        return stage1Detections;
    }

    /**
     * Returns the list of detections for stage 2.
     *
     * @return List of detections for stage 2.
     */
    public List<String> getStage2Detections() {
        return stage2Detections;
    }
}
