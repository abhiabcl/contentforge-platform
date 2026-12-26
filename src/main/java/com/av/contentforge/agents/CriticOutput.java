package com.av.contentforge.agents;

import java.util.List;

public record CriticOutput(boolean passed, double groundednessScore, List<String> issues) {}
