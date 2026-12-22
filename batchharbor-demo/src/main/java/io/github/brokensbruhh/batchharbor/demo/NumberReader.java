package io.github.brokensbruhh.batchharbor.demo;

import org.springframework.batch.infrastructure.item.support.AbstractItemCountingItemStreamItemReader;

/**
 * Produces numbers 1..total. Saves its position, so a restart continues from it.
 */
public class NumberReader extends AbstractItemCountingItemStreamItemReader<Long> {

	private final long total;

	private long current;

	public NumberReader(long total) {
		this.total = total;
		setName("numberReader");
	}

	@Override
	protected Long doRead() {
		return (this.current < this.total) ? ++this.current : null;
	}

	@Override
	protected void jumpToItem(int itemIndex) {
		this.current = itemIndex;
	}

	@Override
	protected void doOpen() {
		this.current = 0;
	}

	@Override
	protected void doClose() {
	}

}
