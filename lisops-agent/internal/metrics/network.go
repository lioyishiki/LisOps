package metrics

import "time"

// networkCounter 保存批准接口聚合的累计计数和单调时刻。
type networkCounter struct {
	receive, transmit, receiveErrors, transmitErrors uint64
	at                                               time.Time
}

// networkObservations 生成累计量及速率，首样本、任一计数回退和零时差均不伪造速率。
func networkObservations(alias string, previous, current networkCounter) []Observation {
	observations := []Observation{Gauge("network_receive_bytes_total", float64(current.receive)), Gauge("network_transmit_bytes_total", float64(current.transmit)), Gauge("network_receive_errors_total", float64(current.receiveErrors)), Gauge("network_transmit_errors_total", float64(current.transmitErrors))}
	seconds := current.at.Sub(previous.at).Seconds()
	reset := !previous.at.IsZero() && (current.receive < previous.receive || current.transmit < previous.transmit || current.receiveErrors < previous.receiveErrors || current.transmitErrors < previous.transmitErrors)
	for index, semantic := range []string{"network_receive_bytes_per_second", "network_transmit_bytes_per_second"} {
		observation := Missing(semantic, "INSUFFICIENT_SAMPLE")
		if reset {
			observation.Quality = "COUNTER_RESET"
		}
		if !previous.at.IsZero() && seconds > 0 && current.receive >= previous.receive && current.transmit >= previous.transmit && current.receiveErrors >= previous.receiveErrors && current.transmitErrors >= previous.transmitErrors {
			delta := current.receive - previous.receive
			if index == 1 {
				delta = current.transmit - previous.transmit
			}
			observation = Gauge(semantic, float64(delta)/seconds)
		}
		observations = append(observations, observation)
	}
	for index := range observations {
		observations[index].Dimension, observations[index].Alias = "device", alias
	}
	return observations
}
